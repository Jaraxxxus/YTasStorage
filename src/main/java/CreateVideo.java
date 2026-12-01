import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class CreateVideo {
    public static void main(String[] args) {
        if (args.length != 3 || !(args[0].equals("encode") || args[0].equals("decode"))) {
            System.err.println("Usage: java -jar ytasstorage-1.0-SNAPSHOT.jar encode <file> <video.mkv>");
            System.err.println("       java -jar ytasstorage-1.0-SNAPSHOT.jar decode <video.mkv> <file>");
            System.exit(2);
        }

        try {
            Path input = Path.of(args[1]);
            Path output = Path.of(args[2]).toAbsolutePath();
            if (!Files.isRegularFile(input)) {
                throw new IOException("Input is not a regular file: " + input);
            }
            if (Files.exists(output, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Output already exists: " + output);
            }

            Path temporary = Files.createTempFile(output.getParent(), ".ytasstorage-", ".tmp");
            try {
                if (args[0].equals("encode")) {
                    VideoArchive.encode(input, temporary);
                } else {
                    VideoArchive.decode(input, temporary);
                }
                Files.move(temporary, output);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Operation interrupted.");
            System.exit(1);
        } catch (IOException | IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }
}
