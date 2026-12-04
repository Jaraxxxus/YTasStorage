import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.Properties;
import java.util.zip.CRC32;

final class ColorFrames {
    static final int WIDTH = 1280;
    static final int HEIGHT = 720;
    static final int HEADER_HEIGHT = 16;
    private static final int HEADER_MAGIC = 0x59434c31; // YCL1
    private static final int HEADER_BYTES = Integer.BYTES + 2 + Integer.BYTES;
    private static final int RGB_BYTES = WIDTH * HEIGHT * 3;

    private final int square;
    private final int step;
    private final int levels;
    private final int bits;
    private final int mask;
    private final int frameBytes;
    private final int columns;
    private final int firstDataRow;
    private final int firstFrameBytes;

    private ColorFrames(int square, int step) {
        this.square = square;
        this.step = step;
        levels = 255 / step + 1;
        bits = 31 - Integer.numberOfLeadingZeros(levels * levels * levels);
        mask = (1 << bits) - 1;
        columns = WIDTH / square;
        firstDataRow = (HEADER_HEIGHT + square - 1) / square;
        frameBytes = columns * (HEIGHT / square) * bits / Byte.SIZE;
        firstFrameBytes = columns * (HEIGHT / square - firstDataRow) * bits / Byte.SIZE;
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
            return validate(square, step);
        } catch (NumberFormatException ignored) {
            // Report the valid ranges for missing and malformed values too.
        }
        throw new IOException("Frame config needs squareSize (8–32, multiple of 4) and colorStep (2–64).");
    }

    private static ColorFrames validate(int square, int step) throws IOException {
        if (square < 8 || square > 32 || square % 4 != 0 || step < 2 || step > 64) {
            throw new IOException("Frame settings need squareSize (8–32, multiple of 4) and colorStep (2–64).");
        }
        return new ColorFrames(square, step);
    }

    static ColorFrames readHeader(byte[] strip) throws IOException {
        if (strip.length != WIDTH * HEADER_HEIGHT) {
            return null;
        }
        byte[] header = new byte[HEADER_BYTES];
        int margin = HEADER_HEIGHT / 4;
        for (int bit = 0; bit < header.length * Byte.SIZE; bit++) {
            int sum = 0;
            for (int y = margin; y < HEADER_HEIGHT - margin; y++) {
                int start = y * WIDTH + bit * HEADER_HEIGHT + margin;
                for (int x = start; x < start + HEADER_HEIGHT - 2 * margin; x++) {
                    sum += Byte.toUnsignedInt(strip[x]);
                }
            }
            int value = sum >= 128 * margin * margin * 4 ? 1 : 0;
            int index = bit / Byte.SIZE;
            header[index] = (byte) ((header[index] << 1) | value);
        }
        ByteBuffer fields = ByteBuffer.wrap(header);
        if (fields.getInt() != HEADER_MAGIC) {
            return null;
        }
        int square = Byte.toUnsignedInt(fields.get());
        int step = Byte.toUnsignedInt(fields.get());
        if (fields.getInt() != headerChecksum(header)) {
            throw new IOException("Color frame header checksum does not match.");
        }
        return validate(square, step);
    }

    private void writeHeader(byte[] rgb) {
        byte[] header = new byte[HEADER_BYTES];
        ByteBuffer.wrap(header).putInt(HEADER_MAGIC).put((byte) square).put((byte) step)
                .putInt(headerChecksum(header));
        for (int bit = 0; bit < header.length * Byte.SIZE; bit++) {
            int value = (header[bit / Byte.SIZE] >>> (7 - bit % Byte.SIZE)) & 1;
            for (int y = 0; y < HEADER_HEIGHT; y++) {
                int start = (y * WIDTH + bit * HEADER_HEIGHT) * 3;
                Arrays.fill(rgb, start, start + HEADER_HEIGHT * 3, (byte) (value * 255));
            }
        }
    }

    private static int headerChecksum(byte[] header) {
        CRC32 checksum = new CRC32();
        checksum.update(header, 0, HEADER_BYTES - Integer.BYTES);
        return (int) checksum.getValue();
    }

    int frameBytes() {
        return frameBytes;
    }

    int firstFrameBytes() {
        return firstFrameBytes;
    }

    private int symbolCount(byte[] bytes) {
        return (bytes.length * Byte.SIZE + bits - 1) / bits;
    }

    private void render(byte[] bytes, byte[] rgb, boolean firstFrame) {
        int buffer = 0;
        int available = 0;
        int offset = 0;
        int rowOffset = firstFrame ? firstDataRow : 0;
        int symbols = symbolCount(bytes);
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
            int y = (i / columns + rowOffset) * square;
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

    private void sample(byte[] rgb, byte[] bytes, boolean firstFrame) {
        int buffer = 0;
        int available = 0;
        int offset = 0;
        int rowOffset = firstFrame ? firstDataRow : 0;
        int margin = square / 4;
        int center = square - 2 * margin;
        int quantum = center * center * step;
        int symbols = symbolCount(bytes);
        for (int i = 0; i < symbols; i++) {
            int x = i % columns * square + margin;
            int y = (i / columns + rowOffset) * square + margin;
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
            private byte[] bytes = new byte[firstFrameBytes];
            private boolean firstFrame = true;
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
                render(bytes, rgb, firstFrame);
                if (firstFrame) {
                    writeHeader(rgb);
                }
                output.write(rgb);
                if (firstFrame) {
                    Arrays.fill(rgb, (byte) 0);
                    bytes = new byte[frameBytes];
                    firstFrame = false;
                }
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
            private byte[] bytes = new byte[firstFrameBytes];
            private boolean firstFrame = true;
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
                if (!firstFrame && bytes.length != frameBytes) {
                    bytes = new byte[frameBytes];
                }
                sample(rgb, bytes, firstFrame);
                firstFrame = false;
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
