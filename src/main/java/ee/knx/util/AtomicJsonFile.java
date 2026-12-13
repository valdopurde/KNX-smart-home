package ee.knx.util;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Crash-safe atomic JSON file writer for Raspberry Pi / ext4:
 * writes UTF-8 bytes to a unique sibling temp file, fsyncs via {@link FileChannel#force(boolean)},
 * atomically renames over the target, and cleans up the temp file on failure.
 */
public final class AtomicJsonFile {

    private static final Logger LOG = Logger.getLogger(AtomicJsonFile.class.getName());

    private AtomicJsonFile() {}

    public static void write(Path target, String json) throws IOException {
        Path absTarget = target.toAbsolutePath();
        Path parent = absTarget.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        String prefix = "." + absTarget.getFileName().toString() + ".tmp-";
        Path tmp = Files.createTempFile(parent, prefix, ".tmp");
        boolean moved = false;
        try {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            try {
                Files.move(tmp, absTarget, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, absTarget, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            syncDirectoryQuietly(parent);
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException cleanupEx) {
                    LOG.log(Level.FINE, "Could not clean up temp file " + tmp + ": " + cleanupEx.getMessage());
                }
            }
        }
    }

    private static void syncDirectoryQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        try (FileChannel dirChannel = FileChannel.open(dir, StandardOpenOption.READ)) {
            dirChannel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Directory fsync is unsupported on some platforms/filesystems (e.g. Windows or virtual FS)
        }
    }

    public static void backupCorruptFileQuietly(Path target) {
        if (target == null || !Files.exists(target)) {
            return;
        }
        try {
            Path abs = target.toAbsolutePath();
            Path backup = abs.resolveSibling(abs.getFileName().toString() + ".corrupt");
            Files.copy(abs, backup, StandardCopyOption.REPLACE_EXISTING);
            LOG.warning("Backed up unreadable JSON file " + abs + " to " + backup);
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not back up corrupt file " + target + ": " + ex.getMessage());
        }
    }
}
