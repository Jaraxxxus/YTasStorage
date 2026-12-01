# YTasStorage

YTasStorage stores a file as grayscale pixels in a lossless FFV1 video in a Matroska container. It supports empty files and arbitrary binary data. On decode it verifies the SHA-256 checksum before publishing the output.

## Build and use

Install JDK 17 or newer, Maven 3.6.3 or newer, and FFmpeg 5.1 or newer. Make sure `ffmpeg` is on your PATH.

```sh
mvn package
java -jar target/ytasstorage-1.0-SNAPSHOT.jar encode input.zip archive.mkv
java -jar target/ytasstorage-1.0-SNAPSHOT.jar decode archive.mkv restored.zip
cmp input.zip restored.zip
```

Choose an output path that does not already exist. The archive stores file contents, so you choose the restored filename yourself.

The format requires the original pixel values. Uploading to YouTube or transcoding to a lossy codec can destroy the payload. The historical `test.mov` predates this archive format.

## Integration test

With Python 3.9 or newer and `ffprobe` on your PATH, run:

```sh
mvn package
python3 tests/roundtrip.py
```

The test generates a 1 MiB binary file, checks that the encoded video is longer than one second, and compares the restored file byte for byte.

## Format version 1

Each 256 × 256 frame stores one byte per pixel in row-major order. The byte stream begins with the eight ASCII bytes `YTAS0001`, followed by an eight-byte big-endian signed payload length, the payload, and its 32-byte SHA-256 digest. Zero bytes pad the final frame.
