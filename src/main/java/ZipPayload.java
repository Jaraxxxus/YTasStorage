import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Enumeration;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

final class ZipPayload {
    private static final int SAMPLE_BYTES = 64 * 1024;
    private static final String FILE_ENTRY = "file";

    static boolean likelyWorthCompressing(Path file) throws IOException {
        byte[] sample;
        try (InputStream input = Files.newInputStream(file)) {
            sample = input.readNBytes(SAMPLE_BYTES);
        }
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (OutputStream deflate = new DeflaterOutputStream(compressed)) {
            deflate.write(sample);
        }
        return compressed.size() + 128L < sample.length * 0.95;
    }

    static long pack(Path input, Path archive, boolean directory) throws IOException {
        Progress progress = new Progress("Compressing", directory ? -1 : Files.size(input));
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            if (!directory) {
                addFile(zip, input, FILE_ENTRY, progress);
                return progress.finish();
            }
            Files.walkFileTree(input, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs)
                        throws IOException {
                    if (!path.equals(input)) {
                        zip.putNextEntry(new ZipEntry(entryName(input, path) + "/"));
                        zip.closeEntry();
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attrs)
                        throws IOException {
                    if (!attrs.isRegularFile()) {
                        throw new IOException("Unsupported directory entry: " + path);
                    }
                    addFile(zip, path, entryName(input, path), progress);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        return progress.finish();
    }

    private static String entryName(Path root, Path path) throws IOException {
        String name = root.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
        if (name.contains("\\")) {
            throw new IOException("Unsupported backslash in path: " + path);
        }
        return name;
    }

    private static void addFile(ZipOutputStream zip, Path file, String name, Progress progress) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        try (InputStream input = Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            progress.copy(input, zip);
        }
        zip.closeEntry();
    }

    static void unpack(Path archive, Path output, boolean directory) throws IOException {
        Progress progress = new Progress("Extracting", -1);
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            if (!directory) {
                ZipEntry file = zip.getEntry(FILE_ENTRY);
                if (zip.size() != 1 || file == null || file.isDirectory()) {
                    throw new IOException("Invalid single-file ZIP payload.");
                }
                extract(zip, file, output, progress);
                progress.finish();
                return;
            }
            Files.createDirectory(output);
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                Path path = output.resolve(name).normalize();
                if (name.indexOf('\\') >= 0 || Path.of(name).isAbsolute()
                        || !path.startsWith(output) || path.equals(output)) {
                    throw new IOException("Invalid path in ZIP payload: " + name);
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(path);
                } else {
                    Files.createDirectories(path.getParent());
                    extract(zip, entry, path, progress);
                }
            }
        }
        progress.finish();
    }

    private static void extract(ZipFile zip, ZipEntry entry, Path path, Progress progress) throws IOException {
        try (InputStream input = zip.getInputStream(entry);
             OutputStream output = Files.newOutputStream(path, java.nio.file.StandardOpenOption.CREATE_NEW)) {
            progress.copy(input, output);
        }
    }
}
