import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;

public final class CreateVideo {
    public static void main(String[] args) {
        if (args.length < 3 || args.length > 4
                || !(args[0].equals("encode") || args[0].equals("decode"))
                || (args.length == 4 && !(args[3].equals("--password") || args[3].equals("--password-stdin")))) {
            System.err.println("Usage: java -jar ytasstorage-1.0-SNAPSHOT.jar encode <file-or-directory> <video.mkv> [--password|--password-stdin]");
            System.err.println("       java -jar ytasstorage-1.0-SNAPSHOT.jar decode <video.mkv> <file-or-directory> [--password|--password-stdin]");
            System.exit(2);
        }

        try {
            boolean encode = args[0].equals("encode");
            String passwordOption = args.length == 4 ? args[3] : null;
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
                Path result = encode ? encode(input, staging, directory, passwordOption)
                        : decode(input, staging, passwordOption);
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

    private static Path encode(Path input, Path staging, boolean directory, String passwordOption)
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
        if (passwordOption != null) {
            Path encrypted = staging.resolve("encrypted");
            char[] password = readPassword(passwordOption);
            try {
                if ("--password".equals(passwordOption)) {
                    confirmPassword(password);
                }
                ProtectedPayload.encrypt(payload, encrypted, type, password);
            } finally {
                Arrays.fill(password, '\0');
            }
            payload = encrypted;
            type = VideoArchive.Payload.PROTECTED;
        }
        Path video = staging.resolve("archive.mkv");
        VideoArchive.encode(payload, video, type);
        return video;
    }

    private static Path decode(Path input, Path staging, String passwordOption) throws IOException, InterruptedException {
        Path payload = staging.resolve("payload");
        VideoArchive.Payload type = VideoArchive.decode(input, payload);
        if (type == VideoArchive.Payload.PROTECTED) {
            Path decrypted = staging.resolve("decrypted");
            char[] password = readPassword(passwordOption);
            try {
                type = ProtectedPayload.decrypt(payload, decrypted, password);
            } finally {
                Arrays.fill(password, '\0');
            }
            payload = decrypted;
        } else if (passwordOption != null) {
            throw new IOException("This archive is not password-protected.");
        }
        if (type == VideoArchive.Payload.RAW) {
            return payload;
        }
        Path restored = staging.resolve("restored");
        ZipPayload.unpack(payload, restored, type == VideoArchive.Payload.ZIP_DIRECTORY);
        return restored;
    }

    private static char[] readPassword(String option) throws IOException {
        char[] password;
        if ("--password-stdin".equals(option)) {
            String line = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
            password = line == null ? null : line.toCharArray();
        } else {
            Console console = System.console();
            if (console == null) {
                throw new IOException("A terminal is required for password entry. Use --password-stdin to read it from stdin.");
            }
            password = console.readPassword("Password: ");
        }
        if (password == null || password.length == 0) {
            throw new IOException("A nonempty password is required.");
        }
        return password;
    }

    private static void confirmPassword(char[] password) throws IOException {
        char[] confirmation = System.console().readPassword("Repeat password: ");
        try {
            if (!Arrays.equals(password, confirmation)) {
                throw new IOException("Passwords do not match.");
            }
        } finally {
            if (confirmation != null) {
                Arrays.fill(confirmation, '\0');
            }
        }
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
