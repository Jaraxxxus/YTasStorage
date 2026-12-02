import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

final class Progress {
    private final String stage;
    private final long total;
    private long bytes;
    private long lastReport = System.nanoTime();

    Progress(String stage, long total) {
        this.stage = stage;
        this.total = total;
        System.err.println(stage + "...");
    }

    void advance(long count) {
        bytes += count;
        long now = System.nanoTime();
        if (now - lastReport >= TimeUnit.SECONDS.toNanos(1)) {
            report();
            lastReport = now;
        }
    }

    long finish() {
        report();
        return bytes;
    }

    void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
            advance(count);
        }
    }

    private void report() {
        System.err.println(stage + ": " + bytes + (total >= 0 ? " / " + total : "") + " bytes");
    }
}
