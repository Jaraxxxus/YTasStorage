# YTasStorage

YTasStorage stores a file or a directory as grayscale pixels in a lossless FFV1 video in a Matroska container. It supports empty files and arbitrary binary data. On decode it verifies the SHA-256 checksum before publishing the output.

## Build and use

Install JDK 17 or newer, Maven 3.6.3 or newer, and FFmpeg 5.1 or newer. Make sure `ffmpeg` is on your PATH.

```sh
mvn package
java -jar target/ytasstorage-1.0-SNAPSHOT.jar encode input.zip archive.mkv
java -jar target/ytasstorage-1.0-SNAPSHOT.jar decode archive.mkv restored.zip
cmp input.zip restored.zip
java -jar target/ytasstorage-1.0-SNAPSHOT.jar encode input-directory directory.mkv
java -jar target/ytasstorage-1.0-SNAPSHOT.jar decode directory.mkv restored-directory
```

Choose an output path that does not already exist. Directory inputs are always packed as ZIP and restored with their relative paths and empty subdirectories. The output video must be outside the source directory. Directory archives support regular files and directories and reject symbolic links and special files.

For a single file, the encoder tests the first 64 KiB with DEFLATE. It tries ZIP if the sample, allowing 128 bytes for ZIP overhead, shrinks by at least 5%. It keeps the ZIP only if the complete archive is smaller than the original. ZIP packing and unpacking use temporary disk space beside the output.

The format requires the original pixel values. Uploading to YouTube or transcoding to a lossy codec can destroy the payload. The historical `test.mov` predates this archive format.

## Integration test

With Python 3.9 or newer and `ffprobe` on your PATH, run:

```sh
mvn package
python3 tests/roundtrip.py
```

The tests cover raw binary data in a video longer than one second, ZIP compression of a single file, directory contents and empty subdirectories, and decoding version 1.

## Archive format

Each 256 × 256 frame stores one byte per pixel in row-major order. Version 2 starts with the eight ASCII bytes `YTAS0002` and one flag byte. The flag is 0 for a raw file, 1 for a ZIP containing a single member named `file`, and 2 for a directory ZIP. The flag is followed by an eight-byte big-endian signed payload length, the payload, and a 32-byte SHA-256 digest over the flag and payload. Zero bytes pad the final frame.

The decoder also accepts `YTAS0001`, which stores a raw file without a flag and hashes only the payload.
