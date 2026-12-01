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
            metadata = json.loads(probe.stdout)
            self.assertEqual(metadata["streams"], [{"codec_type": "video"}])
            duration = float(metadata["format"]["duration"])
            self.assertGreater(duration, 1.0)

            subprocess.run([*cli, "decode", str(video), str(restored)], check=True, timeout=60)
            recovered = restored.read_bytes()
            self.assertTrue(recovered == payload, "Restored file differs from the original")
            print(f"{duration:.3f} s, {len(recovered)} bytes, SHA-256 {hashlib.sha256(recovered).hexdigest()}")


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
