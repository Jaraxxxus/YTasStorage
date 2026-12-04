"""Test file recovery through the packaged YTasStorage CLI."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import random
import subprocess
import tempfile
import unittest


class VideoRoundTrip(unittest.TestCase):
    jar: Path

    def test_binary_file_survives_video_round_trip(self):
        payload = random.Random(42).randbytes(1024 * 1024)
        with tempfile.TemporaryDirectory(prefix="ytasstorage-") as directory:
            workspace = Path(directory)
            source = workspace / "original file.bin"
            video = workspace / "archive video.mkv"
            restored = workspace / "restored file.bin"
            source.write_bytes(payload)

            cli = ["java", "-jar", str(self.jar)]
            encoded = subprocess.run(
                [*cli, "encode", str(source), str(video)], capture_output=True, text=True, check=True, timeout=60,
            )
            self.assertEqual(encoded.stdout, "")
            self.assertIn("Writing video: 1048576 / 1048576 bytes", encoded.stderr)
            probe = subprocess.run(
                [
                    "ffprobe", "-v", "error", "-select_streams", "v:0",
                    "-show_entries", "stream=codec_type:format=duration",
                    "-of", "json", str(video),
                ],
                check=True,
                capture_output=True,
                text=True,
                timeout=60,
            )
            self.assertEqual(self.payload_flag(video), 0)
            metadata = json.loads(probe.stdout)
            self.assertEqual(metadata["streams"], [{"codec_type": "video"}])
            duration = float(metadata["format"]["duration"])
            self.assertGreater(duration, 1.0)

            subprocess.run([*cli, "decode", str(video), str(restored)], check=True, timeout=60)
            recovered = restored.read_bytes()
            self.assertTrue(recovered == payload, "Restored file differs from the original")
            print(f"{duration:.3f} s, {len(recovered)} bytes, SHA-256 {hashlib.sha256(recovered).hexdigest()}")

    def first_frame(self, video):
        return subprocess.run(
            ["ffmpeg", "-v", "error", "-i", str(video), "-frames:v", "1",
             "-pix_fmt", "gray", "-f", "rawvideo", "pipe:1"],
            check=True, capture_output=True, timeout=60,
        ).stdout

    def payload_flag(self, video):
        frame = self.first_frame(video)
        self.assertEqual(frame[:8], b"YTASV001")
        return frame[8]

    def test_compressible_file_uses_zip(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source, video, restored = (root / name for name in ("input", "video.mkv", "output"))
            source.write_bytes(b"repeated line\n" * 100_000)
            cli = ["java", "-jar", str(self.jar)]
            subprocess.run([*cli, "encode", str(source), str(video)], check=True, timeout=60)
            self.assertEqual(self.payload_flag(video), 1)
            subprocess.run([*cli, "decode", str(video), str(restored)], check=True, timeout=60)
            self.assertTrue(restored.read_bytes() == source.read_bytes())

    def test_directory_round_trip_preserves_tree(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source, video, restored = (root / name for name in ("input", "video.mkv", "output"))
            (source / "sub dir" / "empty").mkdir(parents=True)
            (source / "sub dir" / "binary.bin").write_bytes(bytes(range(256)) * 1024)
            (source / "пример.txt").write_text("данные", encoding="utf-8")
            (source / "zero").touch()
            cli = ["java", "-jar", str(self.jar)]
            subprocess.run([*cli, "encode", str(source), str(video)], check=True, timeout=60)
            self.assertEqual(self.payload_flag(video), 2)
            info = subprocess.run(
                [*cli, "info", str(video)], capture_output=True, text=True, check=True, timeout=60,
            )
            self.assertIn("Type: directory", info.stdout)
            self.assertIn("Original name: input", info.stdout)
            self.assertIn("Original size: 262156 bytes", info.stdout)
            self.assertIn("Password required: no", info.stdout)
            subprocess.run([*cli, "decode", str(video), str(restored)], check=True, timeout=60)
            self.assertEqual(
                {path.relative_to(restored) for path in restored.rglob("*")},
                {path.relative_to(source) for path in source.rglob("*")},
            )
            for path in source.rglob("*"):
                recovered = restored / path.relative_to(source)
                self.assertEqual(recovered.is_dir(), path.is_dir())
                if path.is_file():
                    self.assertEqual(recovered.read_bytes(), path.read_bytes())

    def test_protected_multiframe_file_requires_correct_password(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source, video, second, restored = (
                root / name for name in ("original", "video.mkv", "second.mkv", "restored")
            )
            payload = random.Random(123).randbytes(1024 * 1024)
            source.write_bytes(payload)
            cli = ["java", "-jar", str(self.jar)]
            password = "длинный тестовый пароль\n"
            for destination in (video, second):
                subprocess.run(
                    [*cli, "encode", str(source), str(destination), "--password-stdin"],
                    input=password, encoding="utf-8", check=True, timeout=60,
                )
                self.assertEqual(self.payload_flag(destination), 3)
            self.assertNotEqual(self.first_frame(video), self.first_frame(second))
            public_info = subprocess.run(
                [*cli, "info", str(video)], capture_output=True, text=True, check=True, timeout=60,
            )
            self.assertIn("Password required: yes", public_info.stdout)
            self.assertNotIn("Original name:", public_info.stdout)
            private_info = subprocess.run(
                [*cli, "info", str(video), "--password-stdin"],
                input=password, encoding="utf-8", capture_output=True, check=True, timeout=60,
            )
            self.assertIn("Original name: original", private_info.stdout)
            self.assertIn("Original size: 1048576 bytes", private_info.stdout)

            missing = subprocess.run(
                [*cli, "decode", str(video), str(restored)], stdin=subprocess.DEVNULL,
                capture_output=True, text=True, timeout=60,
            )
            self.assertNotEqual(missing.returncode, 0)
            self.assertIn("--password-stdin", missing.stderr)
            self.assertFalse(restored.exists())

            wrong = subprocess.run(
                [*cli, "decode", str(video), str(restored), "--password-stdin"],
                input="wrong password\n", encoding="utf-8", capture_output=True, timeout=60,
            )
            self.assertNotEqual(wrong.returncode, 0)
            self.assertIn("Incorrect password", wrong.stderr)
            self.assertFalse(restored.exists())
            self.assertFalse(list(root.glob(".ytasstorage-*")))

            subprocess.run(
                [*cli, "decode", str(video), str(restored), "--password-stdin"],
                input=password, encoding="utf-8", check=True, timeout=60,
            )
            self.assertTrue(restored.read_bytes() == payload)

    def test_protected_directory_and_empty_file(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            empty = root / "empty"
            empty.touch()
            folder = root / "folder"
            (folder / "empty subdirectory").mkdir(parents=True)
            (folder / "text").write_text("secret", encoding="utf-8")
            cli = ["java", "-jar", str(self.jar)]
            for source in (empty, folder):
                with self.subTest(source=source.name):
                    video = root / (source.name + ".mkv")
                    restored = root / (source.name + "-restored")
                    for command, input_path, output_path in (
                        ("encode", source, video), ("decode", video, restored)
                    ):
                        subprocess.run(
                            [*cli, command, str(input_path), str(output_path), "--password-stdin"],
                            input="test password\n", text=True, check=True, timeout=60,
                        )
                    if source.is_dir():
                        self.assertTrue((restored / "empty subdirectory").is_dir())
                        self.assertEqual((restored / "text").read_bytes(), b"secret")
                    else:
                        self.assertEqual(restored.read_bytes(), b"")

    def test_color_grid_is_read_without_config(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            config = root / "frames.properties"
            config.write_text("squareSize=12\ncolorStep=20\n", encoding="ascii")
            encode_env = dict(os.environ, YTAS_FRAME_CONFIG=str(config))
            source, video, restored = (root / name for name in ("input.bin", "video.mkv", "restored.bin"))
            payload = random.Random(9).randbytes(64 * 1024 + 1)
            source.write_bytes(payload)
            cli = ["java", "-jar", str(self.jar)]
            subprocess.run([*cli, "encode", str(source), str(video)], env=encode_env, check=True, timeout=60)
            config.unlink()
            info = subprocess.run(
                [*cli, "info", str(video)], capture_output=True, text=True, check=True, timeout=60,
            )
            self.assertIn("Original size: 65537 bytes", info.stdout)
            subprocess.run([*cli, "decode", str(video), str(restored)], env=encode_env, check=True, timeout=60)
            self.assertTrue(restored.read_bytes() == payload)

    def test_color_header_survives_resized_h264_video(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            config = root / "frames.properties"
            config.write_text("squareSize=16\ncolorStep=48\n", encoding="ascii")
            source, video, transcoded, restored = (
                root / name for name in ("input.bin", "video.mkv", "small.mp4", "restored.bin")
            )
            payload = random.Random(42).randbytes(12 * 1024)
            source.write_bytes(payload)
            cli = ["java", "-jar", str(self.jar)]
            subprocess.run(
                [*cli, "encode", str(source), str(video)], env=dict(os.environ, YTAS_FRAME_CONFIG=str(config)),
                check=True, timeout=60,
            )
            subprocess.run(
                ["ffmpeg", "-v", "error", "-i", str(video), "-vf", "scale=-2:480",
                 "-c:v", "libx264", "-preset", "fast", "-crf", "23", "-pix_fmt", "yuv420p", str(transcoded)],
                check=True, timeout=60,
            )
            subprocess.run([*cli, "decode", str(transcoded), str(restored)], check=True, timeout=60)
            self.assertTrue(restored.read_bytes() == payload)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--jar", type=Path,
        default=Path(__file__).resolve().parents[1] / "target" / "ytasstorage-1.0-SNAPSHOT.jar",
    )
    args = parser.parse_args()
    os.environ.pop("YTAS_FRAME_CONFIG", None)
    VideoRoundTrip.jar = args.jar.resolve()
    if not VideoRoundTrip.jar.is_file():
        parser.error(f"JAR not found: {VideoRoundTrip.jar}. Run mvn package first.")
    unittest.main(argv=[__file__], verbosity=2)
