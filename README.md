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

## Archive info

```sh
java -jar target/ytasstorage-1.0-SNAPSHOT.jar info archive.mkv
java -jar target/ytasstorage-1.0-SNAPSHOT.jar info private.mkv --password
```

New archives store the original name and size. For a directory, the original size is the sum of its file contents. The default `info` reads the first frame and reports what is in the header. To see the name, type, and original size of a protected archive, pass `--password` or `--password-stdin`. This stages the encrypted payload, checks it with the supplied password, and discards the decrypted contents. Old archives can only show the fields available in their format.

Encoding and decoding report progress on stderr. `info` prints the archive details on stdout.

## Password protection

Use `--password` to enter and confirm a password without echo while encoding. The decoder prompts automatically for protected archives.

```sh
java -jar target/ytasstorage-1.0-SNAPSHOT.jar encode input-directory private.mkv --password
java -jar target/ytasstorage-1.0-SNAPSHOT.jar decode private.mkv restored-directory
```

For automation, add `--password-stdin` and supply one UTF-8 line on standard input. A wrong password or damaged archive leaves no restored file or directory. Protection is applied after ZIP compression. It conceals file contents and directory entries. The video still reveals its stored size and that it is password-protected. Protected operations may stage unencrypted data in a temporary directory beside the output.

## Integration test

With Python 3.9 or newer and `ffprobe` on your PATH, run:

```sh
mvn package
python3 tests/roundtrip.py
```

The tests cover raw binary data in a video longer than one second, ZIP compression of a single file, directory contents and empty subdirectories, decoding version 1, and restoring password-protected files and directories.

## Archive format

Each 256 × 256 frame stores one byte per pixel in row-major order. Version 2 starts with the eight ASCII bytes `YTAS0002` and one flag byte. The flag is 0 for a raw file, 1 for a ZIP containing a single member named `file`, 2 for a directory ZIP, and 3 for a password-protected payload. The flag is followed by an eight-byte big-endian signed payload length, the payload, and a 32-byte SHA-256 digest over the flag and payload. Zero bytes pad the final frame.

The decoder also accepts `YTAS0001`, which stores a raw file without a flag and hashes only the payload.

For flag 3, the payload starts with its underlying type (one byte, 0–2), plaintext payload length (eight bytes, big-endian), a random 16-byte salt, and a random 8-byte nonce prefix. The AES-256 key is derived with PBKDF2-HMAC-SHA-256 and 600,000 iterations. The remaining bytes are AES-GCM chunks of up to 64 KiB of plaintext, each followed by a 16-byte authentication tag. Each chunk uses the prefix and its zero-based 32-bit big-endian index as its nonce, and authenticates the entire protected payload header as associated data. An empty payload has one authenticated zero-length chunk.

New archives use version 3 (`YTAS0003`). For flags 0–2, the payload length is followed by the original name (a two-byte unsigned big-endian UTF-8 byte count and those bytes) and original size (eight signed big-endian bytes). The payload comes after these fields. The digest covers the flag, the serialized metadata, and the payload. Padding still brings the stream to a whole frame.

For flag 3, the outer header and digest have the same layout as in version 2. The serialized metadata is placed at the start of the plaintext before encryption and is included in the plaintext length. The decoder still accepts versions 1 and 2.
