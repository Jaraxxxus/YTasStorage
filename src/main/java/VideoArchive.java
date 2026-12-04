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
    static final int VERSION = 1;
    private static final byte[] MAGIC =
            String.format(java.util.Locale.ROOT, "YTASV%03d", VERSION).getBytes(StandardCharsets.US_ASCII);
    private static final int FRAME_SIDE = 256;
    private static final int FRAME_BYTES = FRAME_SIDE * FRAME_SIDE;
    private static final int DIGEST_BYTES = 32;
    private static final int FIXED_HEADER_BYTES = MAGIC.length + 1 + Long.BYTES;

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

    record Header(Payload payload, long size, ArchiveMetadata metadata) {}

    static void encode(Path input, Path video, Payload payload, ArchiveMetadata metadata) throws IOException, InterruptedException {
        ColorFrames colors = ColorFrames.configured();
        long size = Files.size(input);
        byte[] fields = metadata == null ? new byte[0] : metadata.serialize();
        Process ffmpeg = start(
                "-y", "-f", "rawvideo", "-pixel_format", colors == null ? "gray" : "rgb24",
                "-video_size", colors == null ? FRAME_SIDE + "x" + FRAME_SIDE : ColorFrames.WIDTH + "x" + ColorFrames.HEIGHT,
                "-framerate", "10", "-i", "pipe:0", "-c:v", "ffv1",
                "-pix_fmt", colors == null ? "gray" : "bgr0", "-f", "matroska", video.toString());
        try {
            try (InputStream file = new BufferedInputStream(Files.newInputStream(input));
                 DataOutputStream frames = openFrameWriter(ffmpeg, colors)) {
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
                frames.write(new byte[padding(size, fields.length, colors)]);
            }
            await(ffmpeg);
        } finally {
            ffmpeg.destroyForcibly();
        }
    }

    static Header inspect(Path video) throws IOException, InterruptedException {
        ColorFrames colors = detectColors(video);
        int framesNeeded = 1;
        if (colors != null) {
            int remainingHeader = Math.max(0, ArchiveMetadata.MAX_HEADER_BYTES + FIXED_HEADER_BYTES - colors.firstFrameBytes());
            framesNeeded += (remainingHeader + colors.frameBytes() - 1) / colors.frameBytes();
        }
        Process ffmpeg = startReader(video, colors, framesNeeded);
        try {
            Header header;
            try (DataInputStream input = openFrames(ffmpeg, colors)) {
                header = readHeader(input);
                input.transferTo(OutputStream.nullOutputStream());
            }
            await(ffmpeg);
            return header;
        } finally {
            ffmpeg.destroyForcibly();
        }
    }

    static Header decode(Path video, Path output) throws IOException, InterruptedException {
        ColorFrames colors = detectColors(video);
        Process ffmpeg = startReader(video, colors, 0);
        try {
            Header header;
            try (DataInputStream frames = openFrames(ffmpeg, colors);
                 OutputStream file = new BufferedOutputStream(Files.newOutputStream(output))) {
                header = readHeader(frames);
                MessageDigest digest = newDigest();
                digest.update((byte) header.payload.flag);
                byte[] fields = header.metadata == null ? new byte[0] : header.metadata.serialize();
                digest.update(fields);
                transfer(frames, file, header.size, digest, "Reading video");
                byte[] expected = new byte[DIGEST_BYTES];
                frames.readFully(expected);
                if (!MessageDigest.isEqual(expected, digest.digest())) {
                    throw new IOException("Archive checksum does not match.");
                }
                byte[] padding = new byte[padding(header.size, fields.length, colors)];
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

    private static DataOutputStream openFrameWriter(Process ffmpeg, ColorFrames colors) {
        OutputStream output = ffmpeg.getOutputStream();
        return new DataOutputStream(new BufferedOutputStream(colors == null ? output : colors.writer(output)));
    }

    private static DataInputStream openFrames(Process ffmpeg, ColorFrames colors) {
        InputStream input = ffmpeg.getInputStream();
        return new DataInputStream(new BufferedInputStream(colors == null ? input : colors.reader(input)));
    }

    private static ColorFrames detectColors(Path video) throws IOException, InterruptedException {
        Process ffmpeg = start("-nostdin", "-xerror", "-i", video.toAbsolutePath().toString(), "-map", "0:v:0",
                "-frames:v", "1", "-vf", colorScale() + ",crop=" + ColorFrames.WIDTH + ":" + ColorFrames.HEADER_HEIGHT + ":0:0",
                "-pix_fmt", "gray", "-f", "rawvideo", "pipe:1");
        try {
            byte[] strip;
            try (InputStream stream = ffmpeg.getInputStream()) {
                strip = stream.readNBytes(ColorFrames.WIDTH * ColorFrames.HEADER_HEIGHT);
            }
            await(ffmpeg);
            return ColorFrames.readHeader(strip);
        } finally {
            ffmpeg.destroyForcibly();
        }
    }

    private static String colorScale() {
        return "scale=" + ColorFrames.WIDTH + ":" + ColorFrames.HEIGHT + ":flags=neighbor";
    }

    private static Process startReader(Path video, ColorFrames colors, int frameLimit) throws IOException {
        var arguments = new java.util.ArrayList<>(java.util.List.of(
                "-nostdin", "-xerror", "-i", video.toAbsolutePath().toString(), "-map", "0:v:0"));
        if (frameLimit > 0) {
            arguments.addAll(java.util.List.of("-frames:v", Integer.toString(frameLimit)));
        }
        if (colors != null) {
            arguments.addAll(java.util.List.of("-vf", colorScale()));
        }
        arguments.addAll(java.util.List.of("-pix_fmt", colors == null ? "gray" : "rgb24", "-fps_mode", "passthrough", "-f", "rawvideo", "pipe:1"));
        return start(arguments.toArray(String[]::new));
    }

    private static Header readHeader(DataInputStream input) throws IOException {
        byte[] magic = input.readNBytes(MAGIC.length);
        if (!Arrays.equals(MAGIC, magic)) {
            throw new IOException("Video does not contain a supported YTasStorage archive.");
        }
        Payload payload = Payload.fromFlag(input.readUnsignedByte());
        long size = input.readLong();
        if (size < 0) {
            throw new IOException("Invalid archive length.");
        }
        ArchiveMetadata metadata = payload != Payload.PROTECTED ? ArchiveMetadata.read(input) : null;
        return new Header(payload, size, metadata);
    }

    private static int padding(long size, int metadataBytes, ColorFrames colors) {
        int frameBytes = colors == null ? FRAME_BYTES : colors.frameBytes();
        int firstFrameBytes = colors == null ? FRAME_BYTES : colors.firstFrameBytes();
        int overhead = FIXED_HEADER_BYTES + metadataBytes + DIGEST_BYTES;
        if (size <= firstFrameBytes - overhead) {
            return (int) (firstFrameBytes - overhead - size);
        }
        long remainder = Math.floorMod(size % frameBytes + overhead - firstFrameBytes, frameBytes);
        return (int) ((frameBytes - remainder) % frameBytes);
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
