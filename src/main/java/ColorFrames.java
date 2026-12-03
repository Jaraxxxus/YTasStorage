import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Properties;

final class ColorFrames {
    static final int WIDTH = 1280;
    static final int HEIGHT = 720;
    private static final int RGB_BYTES = WIDTH * HEIGHT * 3;

    private final int square;
    private final int step;
    private final int levels;
    private final int bits;
    private final int mask;
    private final int frameBytes;
    private final int symbols;

    private ColorFrames(int square, int step) {
        this.square = square;
        this.step = step;
        levels = 255 / step + 1;
        bits = 31 - Integer.numberOfLeadingZeros(levels * levels * levels);
        mask = (1 << bits) - 1;
        frameBytes = (WIDTH / square) * (HEIGHT / square) * bits / Byte.SIZE;
        // The final symbol can contain fewer data bits when the frame ends on a byte boundary.
        symbols = (frameBytes * Byte.SIZE + bits - 1) / bits;
    }

    static ColorFrames configured() throws IOException {
        String path = System.getenv("YTAS_FRAME_CONFIG");
        if (path == null || path.isBlank()) {
            return null;
        }
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(Path.of(path))) {
            properties.load(input);
        }
        try {
            int square = Integer.parseInt(properties.getProperty("squareSize", "").strip());
            int step = Integer.parseInt(properties.getProperty("colorStep", "").strip());
            if (square >= 8 && square <= 32 && square % 4 == 0 && step >= 2 && step <= 64) {
                return new ColorFrames(square, step);
            }
        } catch (NumberFormatException ignored) {
            // Report the valid ranges for missing and malformed values too.
        }
        throw new IOException("Frame config needs squareSize (8–32, multiple of 4) and colorStep (2–64).");
    }

    int frameBytes() {
        return frameBytes;
    }

    private void render(byte[] bytes, byte[] rgb) {
        int buffer = 0;
        int available = 0;
        int offset = 0;
        int columns = WIDTH / square;
        for (int i = 0; i < symbols; i++) {
            while (available < bits) {
                int next = offset < bytes.length ? Byte.toUnsignedInt(bytes[offset++]) : 0;
                buffer = (buffer << Byte.SIZE) | next;
                available += Byte.SIZE;
            }
            available -= bits;
            int value = (buffer >>> available) & mask;
            byte red = (byte) (value / (levels * levels) * step);
            byte green = (byte) (value / levels % levels * step);
            byte blue = (byte) (value % levels * step);
            int x = i % columns * square;
            int y = i / columns * square;
            for (int row = 0; row < square; row++) {
                int start = ((y + row) * WIDTH + x) * 3;
                for (int position = start; position < start + square * 3; position += 3) {
                    rgb[position] = red;
                    rgb[position + 1] = green;
                    rgb[position + 2] = blue;
                }
            }
        }
    }

    private void sample(byte[] rgb, byte[] bytes) {
        int buffer = 0;
        int available = 0;
        int offset = 0;
        int columns = WIDTH / square;
        int margin = square / 4;
        int center = square - 2 * margin;
        int quantum = center * center * step;
        for (int i = 0; i < symbols; i++) {
            int x = i % columns * square + margin;
            int y = i / columns * square + margin;
            int red = 0;
            int green = 0;
            int blue = 0;
            for (int row = 0; row < center; row++) {
                int start = ((y + row) * WIDTH + x) * 3;
                for (int position = start; position < start + center * 3; position += 3) {
                    red += Byte.toUnsignedInt(rgb[position]);
                    green += Byte.toUnsignedInt(rgb[position + 1]);
                    blue += Byte.toUnsignedInt(rgb[position + 2]);
                }
            }
            int symbol = (quantize(red, quantum) * levels + quantize(green, quantum)) * levels
                    + quantize(blue, quantum);
            // Use the low bits when quantization lands outside the used palette.
            buffer = (buffer << bits) | (symbol & mask);
            available += bits;
            while (available >= Byte.SIZE && offset < bytes.length) {
                available -= Byte.SIZE;
                bytes[offset++] = (byte) (buffer >>> available);
            }
        }
    }

    private int quantize(int sum, int quantum) {
        return Math.min(levels - 1, (sum + quantum / 2) / quantum);
    }

    OutputStream writer(OutputStream output) {
        return new OutputStream() {
            private final byte[] bytes = new byte[frameBytes];
            private final byte[] rgb = new byte[RGB_BYTES];
            private int used;

            @Override
            public void write(int value) throws IOException {
                bytes[used++] = (byte) value;
                if (used == bytes.length) {
                    writeFrame();
                }
            }

            @Override
            public void write(byte[] source, int offset, int length) throws IOException {
                Objects.checkFromIndexSize(offset, length, source.length);
                while (length > 0) {
                    int count = Math.min(length, bytes.length - used);
                    System.arraycopy(source, offset, bytes, used, count);
                    offset += count;
                    length -= count;
                    used += count;
                    if (used == bytes.length) {
                        writeFrame();
                    }
                }
            }

            private void writeFrame() throws IOException {
                render(bytes, rgb);
                output.write(rgb);
                used = 0;
            }

            @Override
            public void close() throws IOException {
                output.close();
            }
        };
    }

    InputStream reader(InputStream input) {
        return new InputStream() {
            private final byte[] bytes = new byte[frameBytes];
            private final byte[] rgb = new byte[RGB_BYTES];
            private int position = bytes.length;

            @Override
            public int read() throws IOException {
                return ready() ? Byte.toUnsignedInt(bytes[position++]) : -1;
            }

            @Override
            public int read(byte[] target, int offset, int length) throws IOException {
                Objects.checkFromIndexSize(offset, length, target.length);
                if (length == 0) {
                    return 0;
                }
                if (!ready()) {
                    return -1;
                }
                int count = Math.min(length, bytes.length - position);
                System.arraycopy(bytes, position, target, offset, count);
                position += count;
                return count;
            }

            private boolean ready() throws IOException {
                if (position < bytes.length) {
                    return true;
                }
                int count = input.readNBytes(rgb, 0, rgb.length);
                if (count == 0) {
                    return false;
                }
                if (count != rgb.length) {
                    throw new EOFException("Incomplete color frame.");
                }
                sample(rgb, bytes);
                position = 0;
                return true;
            }

            @Override
            public void close() throws IOException {
                input.close();
            }
        };
    }
}
