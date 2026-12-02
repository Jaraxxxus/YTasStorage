import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.SequenceInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

final class ProtectedPayload {
    private static final int SALT_BYTES = 16;
    private static final int NONCE_PREFIX_BYTES = 8;
    private static final int HEADER_BYTES = 1 + Long.BYTES + SALT_BYTES + NONCE_PREFIX_BYTES;
    private static final int TAG_BYTES = 16;
    private static final int CHUNK_BYTES = 64 * 1024;
    private static final long MAX_BYTES = CHUNK_BYTES * (1L << 32);
    private static final int PBKDF2_ITERATIONS = 600_000;

    static void encrypt(Path input, Path output, VideoArchive.Payload type, char[] password, ArchiveMetadata metadata)
            throws IOException {
        byte[] fields = metadata.serialize();
        long size = Math.addExact(Files.size(input), fields.length);
        checkSize(size);
        SecureRandom random = new SecureRandom();
        byte[] salt = new byte[SALT_BYTES];
        byte[] noncePrefix = new byte[NONCE_PREFIX_BYTES];
        random.nextBytes(salt);
        random.nextBytes(noncePrefix);
        byte[] header = ByteBuffer.allocate(HEADER_BYTES).put((byte) type.flag).putLong(size)
                .put(salt).put(noncePrefix).array();

        try (DataInputStream source = new DataInputStream(new SequenceInputStream(
                     new ByteArrayInputStream(fields), new BufferedInputStream(Files.newInputStream(input))));
             OutputStream target = openOutput(output)) {
            target.write(header);
            transform(source, target, Cipher.ENCRYPT_MODE, password, salt, noncePrefix, header, size, false);
        } catch (GeneralSecurityException e) {
            throw new IOException("Could not encrypt archive.", e);
        }
    }

    record Decoded(VideoArchive.Payload type, ArchiveMetadata metadata) {}

    static Decoded decrypt(Path input, OutputStream output, char[] password, boolean hasMetadata) throws IOException {
        try (DataInputStream source = openInput(input)) {
            byte[] header = new byte[HEADER_BYTES];
            source.readFully(header);
            ByteBuffer fields = ByteBuffer.wrap(header);
            VideoArchive.Payload type = VideoArchive.Payload.fromFlag(Byte.toUnsignedInt(fields.get()));
            if (type == VideoArchive.Payload.PROTECTED) {
                throw new IOException("Invalid protected payload type.");
            }
            long size = fields.getLong();
            checkSize(size);
            long chunks = Math.max(1, (size + CHUNK_BYTES - 1) / CHUNK_BYTES);
            if (Files.size(input) != HEADER_BYTES + size + chunks * TAG_BYTES) {
                throw new IOException("Invalid protected payload length.");
            }
            byte[] salt = new byte[SALT_BYTES];
            byte[] noncePrefix = new byte[NONCE_PREFIX_BYTES];
            fields.get(salt).get(noncePrefix);

            ArchiveMetadata metadata = transform(source, output, Cipher.DECRYPT_MODE, password,
                    salt, noncePrefix, header, size, hasMetadata);
            return new Decoded(type, metadata);
        } catch (AEADBadTagException e) {
            throw new IOException("Incorrect password or damaged protected archive.", e);
        } catch (GeneralSecurityException e) {
            throw new IOException("Could not decrypt archive.", e);
        }
    }

    private static ArchiveMetadata transform(DataInputStream source, OutputStream target, int mode, char[] password,
                                  byte[] salt, byte[] noncePrefix, byte[] header, long remaining, boolean readMetadata)
            throws IOException, GeneralSecurityException {
        SecretKeySpec key = deriveKey(password, salt);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        byte[] buffer = new byte[CHUNK_BYTES + TAG_BYTES];
        Progress progress = new Progress(mode == Cipher.ENCRYPT_MODE ? "Encrypting" : "Decrypting", remaining);
        ArchiveMetadata metadata = null;
        int index = 0;
        do {
            int dataBytes = (int) Math.min(remaining, CHUNK_BYTES);
            int inputBytes = dataBytes + (mode == Cipher.DECRYPT_MODE ? TAG_BYTES : 0);
            source.readFully(buffer, 0, inputBytes);
            byte[] nonce = ByteBuffer.allocate(NONCE_PREFIX_BYTES + Integer.BYTES)
                    .put(noncePrefix).putInt(index++).array();
            cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * Byte.SIZE, nonce));
            cipher.updateAAD(header);
            byte[] transformed = cipher.doFinal(buffer, 0, inputBytes);
            if (readMetadata && metadata == null) {
                ByteArrayInputStream firstChunk = new ByteArrayInputStream(transformed);
                metadata = ArchiveMetadata.read(new DataInputStream(firstChunk));
                firstChunk.transferTo(target);
            } else {
                target.write(transformed);
            }
            remaining -= dataBytes;
            progress.advance(dataBytes);
        } while (remaining > 0);
        if (source.read() != -1) {
            throw new IOException("Unexpected data after protected payload.");
        }
        progress.finish();
        return metadata;
    }

    private static SecretKeySpec deriveKey(char[] password, byte[] salt) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(password, salt, PBKDF2_ITERATIONS, 256);
        try {
            byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            try {
                return new SecretKeySpec(key, "AES");
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        } finally {
            spec.clearPassword();
        }
    }

    private static void checkSize(long size) throws IOException {
        if (size < 0 || size > MAX_BYTES) {
            throw new IOException("Unsupported protected payload length.");
        }
    }

    private static DataInputStream openInput(Path input) throws IOException {
        return new DataInputStream(new BufferedInputStream(Files.newInputStream(input)));
    }

    private static OutputStream openOutput(Path output) throws IOException {
        return new BufferedOutputStream(Files.newOutputStream(output));
    }
}
