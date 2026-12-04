"""Compare the RGB square transport before and after video transcoding."""

import argparse
import itertools
import os
from pathlib import Path
import random
import subprocess
import tempfile

import numpy as np


WIDTH = 1280
HEIGHT = 720
HEADER_HEIGHT = 16
CODECS = {
    "h264": ("libx264", "-crf", "23", "-preset", "fast"),
    "vp9": ("libvpx-vp9", "-crf", "30", "-b:v", "0", "-deadline", "realtime"),
    "av1": ("libaom-av1", "-crf", "30", "-b:v", "0", "-cpu-used", "8"),
}
FFMPEG = ("ffmpeg", "-v", "error", "-filter_threads", "2")


def cell_colors(video, square, step):
    raw = subprocess.check_output([
        *FFMPEG, "-i", str(video), "-vf", f"scale={WIDTH}:{HEIGHT}:flags=neighbor",
        "-fps_mode", "passthrough", "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1",
    ], timeout=120)
    columns, rows = WIDTH // square, HEIGHT // square
    frames = np.frombuffer(raw, dtype=np.uint8).reshape(-1, HEIGHT, WIDTH, 3)
    cells = frames[:, :rows * square, :columns * square].reshape(-1, rows, square, columns, square, 3)
    margin = square // 4
    center = cells[:, :, margin:-margin, :, margin:-margin]
    average = center.mean(axis=(2, 4))
    return np.minimum(255 // step, np.floor(average / step + 0.5)).astype(np.uint8)


def compare(root, jar, square, step, codecs, heights, data):
    config = root / "frames.properties"
    config.write_text(f"squareSize={square}\ncolorStep={step}\n", encoding="ascii")
    read_env = dict(os.environ)
    read_env.pop("YTAS_FRAME_CONFIG", None)
    encode_env = dict(read_env, YTAS_FRAME_CONFIG=str(config))
    cli = ["java", "-jar", str(jar)]
    source, master, restored = (root / name for name in ("input.bin", "archive.mkv", "restored.bin"))
    source.write_bytes(data)
    subprocess.run(
        [*cli, "encode", str(source), str(master)], env=encode_env, check=True, capture_output=True, timeout=120,
    )
    original = cell_colors(master, square, step)
    for codec, height in itertools.product(codecs, heights):
        video = root / f"{codec}-{height}.mkv"
        subprocess.run([
            *FFMPEG, "-i", str(master), "-vf", f"scale=-2:{height}", "-c:v", CODECS[codec][0],
            *CODECS[codec][1:], "-threads", "4", "-pix_fmt", "yuv420p", str(video),
        ], check=True, timeout=120)
        actual = cell_colors(video, square, step)
        header_rows = (HEADER_HEIGHT + square - 1) // square
        errors = "frame-count-mismatch"
        if actual.shape == original.shape:
            wrong = np.any(original != actual, axis=-1)
            wrong[0, :header_rows] = False
            errors = np.count_nonzero(wrong)
        restored.unlink(missing_ok=True)
        decode = subprocess.run(
            [*cli, "decode", str(video), str(restored)], env=read_env, capture_output=True, timeout=120,
        )
        exact = decode.returncode == 0 and restored.read_bytes() == data
        total = original.size // 3 - header_rows * (WIDTH // square)
        print(f"{square},{step},{codec},{height},{errors},{total},{video.stat().st_size},{exact}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=Path("target/ytasstorage-1.0-SNAPSHOT.jar"))
    parser.add_argument("--squares", type=int, nargs="+", default=[16])
    parser.add_argument("--steps", type=int, nargs="+", default=[8, 16, 20])
    parser.add_argument("--codecs", choices=CODECS, nargs="+", default=list(CODECS))
    parser.add_argument("--heights", type=int, nargs="+", default=[720, 480])
    args = parser.parse_args()
    data = random.Random(42).randbytes(48 * 1024)
    print("square,step,codec,height,wrong_cells,total_cells,video_bytes,exact", flush=True)
    with tempfile.TemporaryDirectory(prefix="ytas-color-experiment-") as directory:
        for index, (square, step) in enumerate(itertools.product(args.squares, args.steps)):
            root = Path(directory) / str(index)
            root.mkdir()
            compare(root, args.jar.resolve(), square, step, args.codecs, args.heights, data)


if __name__ == "__main__":
    main()
