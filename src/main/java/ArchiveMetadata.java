import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

record ArchiveMetadata(String name, long size) {
    private static final int MAX_NAME_BYTES = 4096;
    static final int MAX_HEADER_BYTES = Short.BYTES + MAX_NAME_BYTES + Long.BYTES;

    byte[] serialize() throws IOException {
        byte[] encodedName = name.getBytes(StandardCharsets.UTF_8);
        if (encodedName.length == 0 || encodedName.length > MAX_NAME_BYTES || size < 0) {
            throw new IOException("Invalid archive metadata.");
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(buffer)) {
            output.writeShort(encodedName.length);
            output.write(encodedName);
            output.writeLong(size);
        }
        return buffer.toByteArray();
    }

    static ArchiveMetadata read(DataInputStream input) throws IOException {
        int length = input.readUnsignedShort();
        if (length == 0 || length > MAX_NAME_BYTES) {
            throw new IOException("Invalid archive name length.");
        }
        byte[] name = new byte[length];
        input.readFully(name);
        long size = input.readLong();
        if (size < 0) {
            throw new IOException("Invalid original size.");
        }
        return new ArchiveMetadata(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(name)).toString(), size);
    }
}
