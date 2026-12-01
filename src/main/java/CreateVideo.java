import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

public final class CreateVideo {
    public static void main(String[] args) {
        if (args.length != 3 || !(args[0].equals("encode") || args[0].equals("decode"))) {
            System.err.println("Usage: java -jar ytasstorage-1.0-SNAPSHOT.jar encode <file-or-directory> <video.mkv>");
            System.err.println("       java -jar ytasstorage-1.0-SNAPSHOT.jar decode <video.mkv> <file-or-directory>");
            System.exit(2);
        }

        try {
            boolean encode = args[0].equals("encode");
            Path input = Path.of(args[1]).toRealPath();
            Path output = Path.of(args[2]).toAbsolutePath();
            if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Output already exists: " + output);
            }
            boolean directory = encode && Files.isDirectory(input);
            if (!directory && !Files.isRegularFile(input)) {
                throw new IOException("Unsupported input: " + input);
            }
            Path parent = output.getParent().toRealPath();
            if (directory && parent.startsWith(input)) {
                throw new IOException("Output must be outside the input directory.");
            }

            Path staging = Files.createTempDirectory(parent, ".ytasstorage-");
            try {
                Path result = encode ? encode(input, staging, directory) : decode(input, staging);
                Files.move(result, parent.resolve(output.getFileName()));
            } finally {
                deleteTree(staging);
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

    private static Path encode(Path input, Path staging, boolean directory)
            throws IOException, InterruptedException {
        VideoArchive.Payload type = VideoArchive.Payload.RAW;
        Path payload = input;
        if (directory || ZipPayload.likelyWorthCompressing(input)) {
            Path zip = staging.resolve("payload.zip");
            ZipPayload.pack(input, zip, directory);
            if (directory || Files.size(zip) < Files.size(input)) {
                payload = zip;
                type = directory ? VideoArchive.Payload.ZIP_DIRECTORY : VideoArchive.Payload.ZIP_FILE;
            }
        }
        Path video = staging.resolve("archive.mkv");
        VideoArchive.encode(payload, video, type);
        return video;
    }

    private static Path decode(Path input, Path staging) throws IOException, InterruptedException {
        Path payload = staging.resolve("payload");
        VideoArchive.Payload type = VideoArchive.decode(input, payload);
        if (type == VideoArchive.Payload.RAW) {
            return payload;
        }
        Path restored = staging.resolve("restored");
        ZipPayload.unpack(payload, restored, type == VideoArchive.Payload.ZIP_DIRECTORY);
        return restored;
    }

    private static void deleteTree(Path directory) throws IOException {
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path path, IOException error) throws IOException {
                if (error != null) {
                    throw error;
                }
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
