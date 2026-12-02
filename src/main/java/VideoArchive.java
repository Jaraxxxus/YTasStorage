import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

final class VideoArchive {
    private static final byte[] LEGACY_MAGIC = "YTAS0001".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PREVIOUS_MAGIC = "YTAS0002".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] MAGIC = "YTAS0003".getBytes(StandardCharsets.US_ASCII);
    private static final int FRAME_SIDE = 256;
    private static final int FRAME_BYTES = FRAME_SIDE * FRAME_SIDE;
    private static final int DIGEST_BYTES = 32;

    enum Payload {
        RAW(0), ZIP_FILE(1), ZIP_DIRECTORY(2), PROTECTED(3);

        final int flag;

        Payload(int flag) {
            this.flag = flag;
        }

        static Payload fromFlag(int flag) throws IOException {
            return switch (flag) {
                case 0 -> RAW;
                case 1 -> ZIP_FILE;
                case 2 -> ZIP_DIRECTORY;
                case 3 -> PROTECTED;
                default -> throw new IOException("Unsupported archive flags: " + flag);
            };
        }
    }

    record Header(int version, Payload payload, long size, ArchiveMetadata metadata) {}

    static void encode(Path input, Path video, Payload payload, ArchiveMetadata metadata) throws IOException, InterruptedException {
        long size = Files.size(input);
        byte[] fields = metadata == null ? new byte[0] : metadata.serialize();
        Process ffmpeg = start(
                "-y", "-f", "rawvideo", "-pixel_format", "gray",
                "-video_size", FRAME_SIDE + "x" + FRAME_SIDE, "-framerate", "10",
                "-i", "pipe:0", "-c:v", "ffv1", "-f", "matroska", video.toString());
        try {
            try (InputStream file = new BufferedInputStream(Files.newInputStream(input));
                 DataOutputStream frames = new DataOutputStream(
                         new BufferedOutputStream(ffmpeg.getOutputStream()))) {
                MessageDigest digest = newDigest();
                frames.write(MAGIC);
                frames.writeByte(payload.flag);
                digest.update((byte) payload.flag);
                frames.writeLong(size);
                frames.write(fields);
                digest.update(fields);
                transfer(file, frames, size, digest, "Writing video");
                if (file.read() != -1) {
                    throw new IOException("Input grew while it was being encoded.");
                }
                frames.write(digest.digest());
                frames.write(new byte[padding(size, 3, fields.length)]);
            }
            await(ffmpeg);
        } finally {
            ffmpeg.destroyForcibly();
        }
    }

    static Header inspect(Path video) throws IOException, InterruptedException {
        Process ffmpeg = startReader(video, true);
        try {
            byte[] frame;
            try (InputStream stream = ffmpeg.getInputStream()) {
                frame = stream.readNBytes(FRAME_BYTES);
            }
            await(ffmpeg);
            if (frame.length != FRAME_BYTES) {
                throw new IOException("Video does not contain a complete archive frame.");
            }
            try (DataInputStream input = new DataInputStream(new java.io.ByteArrayInputStream(frame))) {
                return readHeader(input);
            }
        } finally {
            ffmpeg.destroyForcibly();
        }
    }

    static Header decode(Path video, Path output) throws IOException, InterruptedException {
        Process ffmpeg = startReader(video, false);
        try {
            Header header;
            try (DataInputStream frames = new DataInputStream(new BufferedInputStream(ffmpeg.getInputStream()));
                 OutputStream file = new BufferedOutputStream(Files.newOutputStream(output))) {
                header = readHeader(frames);
                MessageDigest digest = newDigest();
                if (header.version != 1) {
                    digest.update((byte) header.payload.flag);
                }
                byte[] fields = header.metadata == null ? new byte[0] : header.metadata.serialize();
                digest.update(fields);
                transfer(frames, file, header.size, digest, "Reading video");
                byte[] expected = new byte[DIGEST_BYTES];
                frames.readFully(expected);
                if (!MessageDigest.isEqual(expected, digest.digest())) {
                    throw new IOException("Archive checksum does not match.");
                }
                byte[] padding = new byte[padding(header.size, header.version, fields.length)];
                frames.readFully(padding);
                if (Arrays.mismatch(padding, new byte[padding.length]) >= 0 || frames.read() != -1) {
                    throw new IOException("Unexpected data after archive checksum.");
                }
            }
            await(ffmpeg);
            return header;
        } finally {
            ffmpeg.destroyForcibly();
        }
    }

    private static Process startReader(Path video, boolean firstFrameOnly) throws IOException {
        var arguments = new java.util.ArrayList<>(java.util.List.of(
                "-nostdin", "-xerror", "-i", video.toAbsolutePath().toString(), "-map", "0:v:0"));
        if (firstFrameOnly) {
            arguments.addAll(java.util.List.of("-frames:v", "1"));
        }
        arguments.addAll(java.util.List.of("-pix_fmt", "gray", "-fps_mode", "passthrough", "-f", "rawvideo", "pipe:1"));
        return start(arguments.toArray(String[]::new));
    }

    private static Header readHeader(DataInputStream input) throws IOException {
        byte[] magic = input.readNBytes(MAGIC.length);
        int version;
        if (Arrays.equals(MAGIC, magic)) {
            version = 3;
        } else if (Arrays.equals(PREVIOUS_MAGIC, magic)) {
            version = 2;
        } else if (Arrays.equals(LEGACY_MAGIC, magic)) {
            version = 1;
        } else {
            throw new IOException("Video does not contain a supported YTasStorage archive.");
        }
        Payload payload = version == 1 ? Payload.RAW : Payload.fromFlag(input.readUnsignedByte());
        long size = input.readLong();
        if (size < 0) {
            throw new IOException("Invalid archive length.");
        }
        ArchiveMetadata metadata = version == 3 && payload != Payload.PROTECTED ? ArchiveMetadata.read(input) : null;
        return new Header(version, payload, size, metadata);
    }

    private static int padding(long size, int version, int metadataBytes) {
        long headerBytes = MAGIC.length + Long.BYTES + (version == 1 ? 0 : 1) + metadataBytes;
        return (int) ((FRAME_BYTES - (size % FRAME_BYTES + headerBytes + DIGEST_BYTES) % FRAME_BYTES) % FRAME_BYTES);
    }

    private static void transfer(InputStream source, OutputStream target, long remaining,
                                 MessageDigest digest, String stage) throws IOException {
        Progress progress = new Progress(stage, remaining);
        byte[] buffer = new byte[FRAME_BYTES];
        while (remaining > 0) {
            int count = source.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (count < 0) {
                throw new EOFException("Unexpected end of file or video frame data.");
            }
            target.write(buffer, 0, count);
            digest.update(buffer, 0, count);
            remaining -= count;
            progress.advance(count);
        }
        progress.finish();
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Java runtime is missing SHA-256", e);
        }
    }

    private static Process start(String... arguments) throws IOException {
        String[] command = new String[arguments.length + 4];
        command[0] = "ffmpeg";
        command[1] = "-hide_banner";
        command[2] = "-loglevel";
        command[3] = "error";
        System.arraycopy(arguments, 0, command, 4, arguments.length);
        return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    private static void await(Process process) throws IOException, InterruptedException {
        int status = process.waitFor();
        if (status != 0) {
            throw new IOException("FFmpeg exited with status " + status + ".");
        }
    }
}
