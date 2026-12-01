"""Test file recovery through the packaged YTasStorage CLI."""

import argparse
import hashlib
import json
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
            subprocess.run([*cli, "encode", str(source), str(video)], check=True, timeout=60)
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

    def payload_flag(self, video):
        frame = subprocess.run(
            ["ffmpeg", "-v", "error", "-i", str(video), "-frames:v", "1",
             "-pix_fmt", "gray", "-f", "rawvideo", "pipe:1"],
            check=True, capture_output=True, timeout=60,
        ).stdout
        self.assertEqual(frame[:8], b"YTAS0002")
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

    def test_legacy_archive_can_still_be_read(self):
        payload = b"version one data"
        frame = b"YTAS0001" + len(payload).to_bytes(8, "big") + payload
        frame += hashlib.sha256(payload).digest()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            video, restored = root / "legacy.mkv", root / "restored"
            subprocess.run(
                ["ffmpeg", "-v", "error", "-f", "rawvideo", "-pixel_format", "gray",
                 "-video_size", "256x256", "-i", "pipe:0", "-c:v", "ffv1", str(video)],
                input=frame.ljust(256 * 256, b"\0"), check=True, timeout=60,
            )
            subprocess.run(
                ["java", "-jar", str(self.jar), "decode", str(video), str(restored)],
                check=True, timeout=60,
            )
            self.assertEqual(restored.read_bytes(), payload)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--jar", type=Path,
        default=Path(__file__).resolve().parents[1] / "target" / "ytasstorage-1.0-SNAPSHOT.jar",
    )
    args = parser.parse_args()
    VideoRoundTrip.jar = args.jar.resolve()
    if not VideoRoundTrip.jar.is_file():
        parser.error(f"JAR not found: {VideoRoundTrip.jar}. Run mvn package first.")
    unittest.main(argv=[__file__], verbosity=2)
