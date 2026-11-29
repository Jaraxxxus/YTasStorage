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
    private static final byte[] MAGIC = "YTAS0001".getBytes(StandardCharsets.US_ASCII);
    private static final int FRAME_SIDE = 256;
    private static final int FRAME_BYTES = FRAME_SIDE * FRAME_SIDE;
    private static final int DIGEST_BYTES = 32;

    static void encode(Path input, Path video) throws IOException, InterruptedException {
        long size = Files.size(input);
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
                frames.writeLong(size);
                transfer(file, frames, size, digest);
                if (file.read() != -1) {
                    throw new IOException("Input grew while it was being encoded.");
                }
                frames.write(digest.digest());
                frames.write(new byte[padding(size)]);
            }
            await(ffmpeg);
        } finally {
            ffmpeg.destroyForcibly();
        }
    }

    static void decode(Path video, Path output) throws IOException, InterruptedException {
        Process ffmpeg = start(
                "-nostdin", "-xerror", "-i", video.toAbsolutePath().toString(), "-map", "0:v:0",
                "-pix_fmt", "gray", "-fps_mode", "passthrough", "-f", "rawvideo", "pipe:1");
        try {
            try (DataInputStream frames = new DataInputStream(
                         new BufferedInputStream(ffmpeg.getInputStream()));
                 OutputStream file = new BufferedOutputStream(Files.newOutputStream(output))) {
                if (!Arrays.equals(MAGIC, frames.readNBytes(MAGIC.length))) {
                    throw new IOException("Video does not contain a supported YTasStorage archive.");
                }
                long size = frames.readLong();
                if (size < 0) {
                    throw new IOException("Invalid archive length.");
                }
                MessageDigest digest = newDigest();
                transfer(frames, file, size, digest);
                byte[] expected = new byte[DIGEST_BYTES];
                frames.readFully(expected);
                if (!MessageDigest.isEqual(expected, digest.digest())) {
                    throw new IOException("Archive checksum does not match.");
                }
                byte[] padding = new byte[padding(size)];
                frames.readFully(padding);
                if (Arrays.mismatch(padding, new byte[padding.length]) >= 0 || frames.read() != -1) {
                    throw new IOException("Unexpected data after archive checksum.");
                }
            }
            await(ffmpeg);
        } finally {
            ffmpeg.destroyForcibly();
        }
    }

    private static int padding(long size) {
        long remainder = (size % FRAME_BYTES + MAGIC.length + Long.BYTES + DIGEST_BYTES) % FRAME_BYTES;
        return (int) ((FRAME_BYTES - remainder) % FRAME_BYTES);
    }

    private static void transfer(InputStream source, OutputStream target, long remaining,
                                 MessageDigest digest) throws IOException {
        byte[] buffer = new byte[FRAME_BYTES];
        while (remaining > 0) {
            int count = source.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (count < 0) {
                throw new EOFException("Unexpected end of file or video frame data.");
            }
            target.write(buffer, 0, count);
            digest.update(buffer, 0, count);
            remaining -= count;
        }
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
