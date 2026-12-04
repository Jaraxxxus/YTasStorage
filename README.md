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

By default, each pixel needs to retain its exact value. Lossy transcoding can corrupt the archive.

## Run with Docker

Build the image from the repo and mount the folder with your files at `/data`. Paths passed to the app are relative to that folder. On Linux, pass your user and group IDs so output files are written as your user.

```sh
docker build -t ytasstorage .
docker run --rm --user "$(id -u):$(id -g)" -v "$PWD:/data" ytasstorage encode input.zip archive.mkv
docker run --rm --user "$(id -u):$(id -g)" -v "$PWD:/data" ytasstorage info archive.mkv
docker run --rm --user "$(id -u):$(id -g)" -v "$PWD:/data" ytasstorage decode archive.mkv restored.zip
```

Add `-it` to `docker run` for interactive password entry. For `--password-stdin`, use `-i` and pass the password on standard input.

## Archive info

```sh
java -jar target/ytasstorage-1.0-SNAPSHOT.jar info archive.mkv
java -jar target/ytasstorage-1.0-SNAPSHOT.jar info private.mkv --password
```

New archives store the original name and size. For a directory, the original size is the sum of its file contents. The default `info` reads the opening frames and reports what is in the header. To see the name, type, and original size of a protected archive, pass `--password` or `--password-stdin`. This stages the encrypted payload, checks it with the supplied password, and discards the decrypted contents.

Encoding and decoding report progress on stderr. `info` prints the archive details on stdout.

## Password protection

Use `--password` to enter and confirm a password without echo while encoding. The decoder prompts automatically for protected archives.

```sh
java -jar target/ytasstorage-1.0-SNAPSHOT.jar encode input-directory private.mkv --password
java -jar target/ytasstorage-1.0-SNAPSHOT.jar decode private.mkv restored-directory
```

For automation, add `--password-stdin` and supply one UTF-8 line on standard input. A wrong password or damaged archive leaves no restored file or directory. Protection is applied after ZIP compression. It conceals file contents and directory entries. The video still reveals its stored size and that it is password-protected. Protected operations may stage unencrypted data in a temporary directory beside the output.

## Color squares

Set `YTAS_FRAME_CONFIG` to a properties file when encoding a color video. If the variable is unset, the encoder uses grayscale. The decoder and `info` detect the layout from the video.

```sh
YTAS_FRAME_CONFIG=config/color-frames.properties \
  java -jar target/ytasstorage-1.0-SNAPSHOT.jar encode input.bin archive.mkv
java -jar target/ytasstorage-1.0-SNAPSHOT.jar decode archive.mkv restored.bin
```

`squareSize` accepts multiples of four from 8 to 32. `colorStep` accepts integers from 2 to 64. The included config starts with 16 × 16 squares and a step of 8. Color frames use 1280 × 720 pixels. The decoder ignores each square's outer quarter on each side and picks the closest channel levels from its center. A square holds as many whole bits as the palette allows (15 at step 8). Squares read left to right and top to bottom. The palette varies blue first, then green, then red. The opening row of the first frame uses fixed 16 × 16 black and white squares. It stores a four-byte marker (`YCL1`), one byte for the size, one for the RGB step, and a four-byte CRC-32 of those six bytes, most significant bit first. Data in the first frame starts at the next full row of configured squares.

To compare settings after lossy transcoding, run the experiment with Python and NumPy installed. It reports how many squares changed, the size of each resulting video, and whether the restored bytes match. The ffmpeg build needs the encoders for whichever codecs you select.

```sh
python3 tests/color_experiment.py --squares 16 --steps 8 16 20 --codecs h264 vp9 av1 --heights 720 480
```

## Integration test

With Python 3.9 or newer and `ffprobe` on your PATH, run:

```sh
mvn package
python3 tests/roundtrip.py
```

The tests cover raw binary data in a video longer than one second, ZIP compression of a single file, directory contents and empty subdirectories, and restoring password-protected files and directories.

## Archive format

In the default grayscale layout, each 256 × 256 frame stores one byte per pixel in row-major order. The current format starts with the eight ASCII bytes `YTASV001`, one flag byte, and an eight-byte big-endian signed payload length. The flag is 0 for a raw file, 1 for a zip containing a single member named `file`, 2 for a directory zip, or 3 for a password-protected payload.

For flags 0–2, the header continues with the original name (a two-byte unsigned big-endian UTF-8 byte count followed by those bytes) and original size (eight signed big-endian bytes). The payload comes next, then a 32-byte SHA-256 digest over the flag, serialized metadata, and payload. Zero bytes pad the stream to a whole frame.

For flag 3, the encrypted payload immediately follows the length. The digest covers the flag and the encrypted payload, then zero bytes pad the frame. The encrypted payload starts with its underlying type (one byte, 0–2), plaintext length (eight bytes, big-endian), a random 16-byte salt, and a random 8-byte nonce prefix. The plaintext starts with the serialized metadata and continues with the original payload before encryption.

The AES-256 key is derived with PBKDF2-HMAC-SHA-256 and 600,000 iterations. The ciphertext is stored in chunks of up to 64 KiB of plaintext, each followed by a 16-byte authentication tag. Each chunk uses the prefix and its zero-based 32-bit big-endian index as the nonce and authenticates the entire encrypted payload header as associated data.
