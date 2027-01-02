package today.honkai.oronix.portal;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.function.BooleanSupplier;

/**
 * One chooser request owns one destination until cancellation or delivery.
 * Only publish touches the runtime tree. Neither provider reads nor closing a
 * provider stream holds the monitor needed by instance teardown.
 */
final class PortalFileDelivery {
    private volatile File destination;
    private File staging;
    private volatile InputStream source;
    private volatile OutputStream sink;

    PortalFileDelivery(File portalDir, int pickerId) {
        destination = new File(portalDir, Integer.toString(pickerId));
    }

    boolean finished() { return destination == null; }

    synchronized boolean finish() {
        if (finished()) return false;
        destination = null;
        return true;
    }

    synchronized File stage(File cache) throws IOException {
        if (finished()) throw new InterruptedIOException();
        if (staging == null) staging = Files.createTempDirectory(cache.toPath(), "portal-").toFile();
        return staging;
    }

    void copy(InputStream in, File file) throws IOException {
        source = in;
        try {
            if (finished()) throw new InterruptedIOException();
            try (OutputStream out = Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW)) {
                // Publish before entering a provider read. A concurrent revocation
                // either closes this descriptor or prevents the first read.
                sink = out;
                if (finished()) throw new InterruptedIOException();
                byte[] buffer = new byte[65536];
                int count;
                while ((count = in.read(buffer)) > 0) {
                    if (finished()) throw new InterruptedIOException();
                    out.write(buffer, 0, count);
                }
            }
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("r--r--r--"));
        } finally {
            sink = null;
            source = null;
        }
    }

    void cancelRead() {
        InputStream in = source;
        if (in != null) {
            try { in.close(); } catch (IOException ignored) {}
        }
    }

    synchronized boolean publish(BooleanSupplier ownsRequest) throws IOException {
        if (finished() || !ownsRequest.getAsBoolean()) return false;
        if (staging != null) {
            File dir = destination.getParentFile();
            if (!dir.mkdir() && !Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Cannot prepare portal directory");
            }
            // Moving a directory between parents needs write access to update "..".
            // Seal it before delivering the paths, still under the revocation lock.
            Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE);
            try {
                Files.setPosixFilePermissions(destination.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"));
            } catch (IOException | RuntimeException failure) {
                Files.move(destination.toPath(), staging.toPath(), StandardCopyOption.ATOMIC_MOVE);
                throw failure;
            }
            staging = null;
        }
        return finish();
    }

    /** The worker and asynchronous cancellation can race to discard a partial copy. */
    File takeStaging() {
        File dir;
        OutputStream out;
        synchronized (this) {
            dir = staging;
            staging = null;
            out = sink;
        }
        // Unlinking alone would keep the copied bytes allocated for as long
        // as a provider ignores cancellation. Close our own file first.
        if (out != null) {
            try { out.close(); } catch (IOException ignored) {}
        }
        return dir;
    }
}
