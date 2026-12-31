package today.honkai.oronix.portal;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

public final class PortalFileDeliveryTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void delete(Path root) throws Exception {
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) {
                if (!path.equals(root)) path.getParent().toFile().setWritable(true);
                Files.delete(path);
            }
        }
    }

    private static boolean hasOpenDescriptor(Path target) throws Exception {
        try (Stream<Path> fds = Files.list(Path.of("/proc/self/fd"))) {
            return fds.anyMatch(fd -> {
                try { return Files.isSameFile(fd, target); }
                catch (java.io.IOException stale) { return false; }
            });
        }
    }

    private static void blockedProvider(Path cache, Path portal) throws Exception {
        PortalFileDelivery old = new PortalFileDelivery(portal.toFile(), 7);
        File pending = old.stage(cache.toFile());
        CompletableFuture<Void> reading = new CompletableFuture<>();
        CompletableFuture<Void> release = new CompletableFuture<>();
        CompletableFuture<Void> closed = new CompletableFuture<>();
        InputStream provider = new InputStream() {
            int reads;
            @Override public int read() { throw new AssertionError(); }

            @Override public int read(byte[] data, int offset, int length) {
                if (++reads == 1) { data[offset] = 1; return 1; }
                reading.complete(null);
                release.join(); // An external provider can ignore close.
                data[offset] = 1;
                return 1;
            }

            @Override public void close() { closed.complete(null); }
        };
        FutureTask<Void> worker = new FutureTask<>(() -> {
            try {
                old.copy(provider, new File(pending, "file"));
                throw new AssertionError("cancelled copy continued");
            } catch (InterruptedIOException expected) {
                check(!old.publish(() -> true), "late copy published");
                check(old.takeStaging() == null, "worker reclaimed discarded files");
            }
            return null;
        });
        Thread thread = new Thread(worker);
        thread.setDaemon(true);
        thread.start();
        Path next = portal.resolve("7/file");
        try {
            reading.get(2, TimeUnit.SECONDS);
            Path partial = pending.toPath().resolve("file");
            check(Files.size(partial) == 1, "expected partial copy before stalled read");
            boolean proc = Files.isDirectory(Path.of("/proc/self/fd"));
            if (proc) check(hasOpenDescriptor(partial), "expected an open output during copy");
            check(CompletableFuture.supplyAsync(old::finish).get(2, TimeUnit.SECONDS),
                "disconnect waited for provider");
            Path discarded = old.takeStaging().toPath();
            if (proc) check(!hasOpenDescriptor(partial), "cancelled provider retained output descriptor");
            delete(discarded);
            old.cancelRead();
            check(closed.isDone() && !worker.isDone(), "read did not remain blocked after close");
            check(!Files.exists(portal), "copy touched guest directory before publication");

            // Reuse both runtime path and picker number before the old read returns.
            Files.createDirectories(next.getParent());
            Files.writeString(next, "successor");
        } finally {
            release.complete(null);
        }
        worker.get(2, TimeUnit.SECONDS);
        check("successor".equals(Files.readString(next)), "stale worker touched successor");
        try {
            old.stage(cache.toFile());
            throw new AssertionError("late metadata query recreated staging");
        } catch (InterruptedIOException expected) {}
        delete(portal);
    }

    private static void publication(Path cache, Path portal) throws Exception {
        PortalFileDelivery replaced = new PortalFileDelivery(portal.toFile(), 7);
        replaced.stage(cache.toFile());
        check(!replaced.publish(() -> false) && !Files.exists(portal), "wrong request published");
        check(replaced.finish(), "revocation lost");
        delete(replaced.takeStaging().toPath());

        PortalFileDelivery delivered = new PortalFileDelivery(portal.toFile(), 7);
        File stage = delivered.stage(cache.toFile());
        for (String name : new String[]{"one", "two"}) {
            delivered.copy(new ByteArrayInputStream(name.getBytes(StandardCharsets.UTF_8)), new File(stage, name));
        }
        check(!Files.exists(portal), "partial batch visible");
        check(delivered.publish(() -> true) && !stage.exists(), "batch commit failed");
        // Disconnect can revoke pending transfers only. The instance owns the delivered directory.
        check(!delivered.finish() && delivered.takeStaging() == null, "disconnect reclaimed delivered copy");
        check(Files.getPosixFilePermissions(portal.resolve("7")).equals(
            PosixFilePermissions.fromString("r-xr-xr-x")), "published directory mode");
        for (String name : new String[]{"one", "two"}) {
            Path file = portal.resolve("7/" + name);
            check(name.equals(Files.readString(file)), "lost delivered " + name);
            check(Files.getPosixFilePermissions(file).equals(
                PosixFilePermissions.fromString("r--r--r--")), "published file mode");
        }
        delete(portal);
        check(!delivered.publish(() -> true) && !Files.exists(portal), "delivery repeated after teardown");
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("portal-delivery-");
        try {
            Path cache = Files.createDirectory(root.resolve("cache"));
            Path portal = Files.createDirectory(root.resolve("runtime")).resolve("portal");
            blockedProvider(cache, portal);
            publication(cache, portal);
            try (Stream<Path> files = Files.list(cache)) {
                check(files.findAny().isEmpty(), "leftover staging files");
            }
        } finally {
            delete(root);
        }
        System.out.println("PortalFileDeliveryTest passed");
    }
}
