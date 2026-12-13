package ee.knx.util;

import ee.knx.json.Json;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Crash-safe atomic JSON file reader and writer for Raspberry Pi / ext4:
 * reads UTF-8 JSON objects with uniform corrupt-file backup handling, and writes UTF-8 bytes
 * to a unique sibling temp file, fsyncs via {@link FileChannel#force(boolean)}, atomically
 * renames over the target, and cleans up the temp file on failure.
 */
public final class AtomicJsonFile {

    private static final Logger LOG = Logger.getLogger(AtomicJsonFile.class.getName());

    public enum ReadStatus {
        OK,
        MISSING_OR_EMPTY,
        CORRUPT,
        IO_ERROR
    }

    public record ReadResult(ReadStatus status, Map<String, Object> root) {
        public boolean isSafeToOverwrite() {
            return status != ReadStatus.IO_ERROR;
        }
    }

    private AtomicJsonFile() {}

    /**
     * Reads and parses a JSON object file from disk.
     * <ul>
     *   <li>{@link ReadStatus#OK}: file existed and parsed into a JSON object ({@code root != null}).</li>
     *   <li>{@link ReadStatus#MISSING_OR_EMPTY}: file does not exist or is blank.</li>
     *   <li>{@link ReadStatus#CORRUPT}: file could not be parsed as a JSON object; backed up to
     *       {@code <file>.corrupt} before returning.</li>
     *   <li>{@link ReadStatus#IO_ERROR}: transient I/O failure reading the file; callers must not
     *       overwrite the existing file on disk.</li>
     * </ul>
     */
    public static ReadResult readObject(Path file, String label) {
        if (file == null || !Files.exists(file)) {
            return new ReadResult(ReadStatus.MISSING_OR_EMPTY, null);
        }
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not read " + label + " from " + file + ": " + ex.getMessage());
            return new ReadResult(ReadStatus.IO_ERROR, null);
        }
        if (content.isEmpty()) {
            return new ReadResult(ReadStatus.MISSING_OR_EMPTY, null);
        }
        try {
            Map<String, Object> root = Json.parseObject(content);
            return new ReadResult(ReadStatus.OK, root);
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, label + " file " + file + " is corrupt ("
                    + ex.getMessage() + "); backing up before rewrite");
            backupCorruptFileQuietly(file);
            return new ReadResult(ReadStatus.CORRUPT, null);
        }
    }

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

    private static void backupCorruptFileQuietly(Path target) {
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
