package ee.knx.util;

import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Crash-safe atomic JSON / NDJSON file reader and writer for Raspberry Pi / ext4:
 * reads UTF-8 JSON objects (with uniform corrupt-file backup handling) and append-only NDJSON
 * files (skipping torn/malformed lines), lists regular directory files safely, writes UTF-8 bytes
 * atomically via sibling temp file + {@link FileChannel#force(boolean)} + atomic rename, and
 * appends UTF-8 NDJSON payloads with {@code fsync}.
 */
public final class AtomicJsonFile {

    private static final Logger LOG = Logger.getLogger(AtomicJsonFile.class.getName());

    public enum ReadStatus {
        OK,
        MISSING_OR_EMPTY,
        CORRUPT,
        IO_ERROR
    }

    public sealed interface ReadResult
            permits ReadResult.Ok, ReadResult.MissingOrEmpty, ReadResult.Corrupt, ReadResult.IoError {
        record Ok(JsonMap root) implements ReadResult {}
        record MissingOrEmpty() implements ReadResult {}
        record Corrupt() implements ReadResult {}
        record IoError() implements ReadResult {}

        ReadResult MISSING_OR_EMPTY = new MissingOrEmpty();
        ReadResult CORRUPT = new Corrupt();
        ReadResult IO_ERROR = new IoError();

        default boolean isSafeToOverwrite() {
            return !(this instanceof IoError);
        }
    }

    public record ReadLinesResult(
            ReadStatus status,
            List<JsonMap> objects,
            boolean missingTrailingNewline
    ) {
        public boolean isReadable() {
            return status != ReadStatus.IO_ERROR;
        }
    }

    public record ListFilesResult(ReadStatus status, List<Path> files) {
        public boolean isReadable() {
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
    public static ReadResult readObject(@Nullable Path file, String label) {
        if (file == null || !Files.exists(file)) {
            return ReadResult.MISSING_OR_EMPTY;
        }
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8).trim();
        } catch (CharacterCodingException ex) {
            LOG.log(Level.WARNING, label + " file " + file + " contains invalid UTF-8 ("
                    + ex.getMessage() + "); backing up before rewrite");
            backupCorruptFileQuietly(file);
            return ReadResult.CORRUPT;
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not read " + label + " from " + file + ": " + ex.getMessage());
            return ReadResult.IO_ERROR;
        }
        if (content.isEmpty()) {
            return ReadResult.MISSING_OR_EMPTY;
        }
        try {
            JsonMap root = Json.parseObject(content);
            return new ReadResult.Ok(root);
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, label + " file " + file + " is corrupt ("
                    + ex.getMessage() + "); backing up before rewrite");
            backupCorruptFileQuietly(file);
            return ReadResult.CORRUPT;
        }
    }

    /**
     * Reads and parses an append-only NDJSON (JSON Lines) file from disk, skipping any individual
     * blank or malformed/truncated lines while reporting whether a non-empty file lacked a trailing
     * newline (e.g. after a mid-append power loss).
     */
    public static ReadLinesResult readJsonLines(@Nullable Path file, String label) {
        if (file == null || !Files.exists(file)) {
            return new ReadLinesResult(ReadStatus.MISSING_OR_EMPTY, List.of(), false);
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not read " + label + " from " + file + ": " + ex.getMessage());
            return new ReadLinesResult(ReadStatus.IO_ERROR, List.of(), false);
        }
        if (bytes.length == 0) {
            return new ReadLinesResult(ReadStatus.MISSING_OR_EMPTY, List.of(), false);
        }
        boolean missingTrailingNewline = bytes[bytes.length - 1] != '\n';
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        List<JsonMap> objects = new ArrayList<>();
        int lineNo = 0;
        int start = 0;
        int len = bytes.length;
        while (start < len) {
            int nl = indexOfNewline(bytes, start);
            int end = nl >= 0 ? nl : len;
            int lineLen = end - start;
            lineNo++;
            int nextStart = nl >= 0 ? nl + 1 : len;
            if (lineLen == 0) {
                start = nextStart;
                continue;
            }
            try {
                decoder.reset();
                String line = decoder.decode(ByteBuffer.wrap(bytes, start, lineLen)).toString().trim();
                if (!line.isEmpty()) {
                    objects.add(Json.parseObject(line));
                }
            } catch (CharacterCodingException | RuntimeException ex) {
                LOG.log(Level.WARNING, "Skipping malformed line " + lineNo + " in " + file.getFileName()
                        + ": " + ex.getMessage());
            }
            start = nextStart;
        }
        return new ReadLinesResult(ReadStatus.OK, List.copyOf(objects), missingTrailingNewline);
    }

    private static int indexOfNewline(byte[] bytes, int fromIndex) {
        for (int i = fromIndex; i < bytes.length; i++) {
            if (bytes[i] == '\n') {
                return i;
            }
        }
        return -1;
    }

    /**
     * Lists direct regular files (excluding directories and symlinks) in {@code dir},
     * distinguishing missing directories from I/O errors.
     */
    public static ListFilesResult listRegularFilesChecked(@Nullable Path dir, String label) {
        if (dir == null || !Files.exists(dir)) {
            return new ListFilesResult(ReadStatus.MISSING_OR_EMPTY, List.of());
        }
        if (!Files.isDirectory(dir)) {
            LOG.log(Level.WARNING, "Could not list " + label + " directory " + dir + ": Not a directory");
            return new ListFilesResult(ReadStatus.IO_ERROR, List.of());
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.forEach(path -> {
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    files.add(path.toAbsolutePath().normalize());
                }
            });
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not list " + label + " directory " + dir + ": " + ex.getMessage());
            return new ListFilesResult(ReadStatus.IO_ERROR, List.of());
        }
        return new ListFilesResult(ReadStatus.OK, List.copyOf(files));
    }

    /**
     * Lists direct regular files (excluding directories and symlinks) in {@code dir}.
     */
    public static List<Path> listRegularFiles(@Nullable Path dir, String label) {
        return listRegularFilesChecked(dir, label).files();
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

    public static void append(Path target, @Nullable String content) throws IOException {
        if (content == null || content.isEmpty()) {
            return;
        }
        Path absTarget = target.toAbsolutePath();
        Path parent = absTarget.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        boolean created = !Files.exists(absTarget);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(
                absTarget,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND)) {
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) {
                ch.write(buf);
            }
            ch.force(true);
        }
        if (created) {
            syncDirectoryQuietly(parent);
        }
    }

    private static void syncDirectoryQuietly(@Nullable Path dir) {
        if (dir == null) {
            return;
        }
        try (FileChannel dirChannel = FileChannel.open(dir, StandardOpenOption.READ)) {
            dirChannel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Directory fsync is unsupported on some platforms/filesystems (e.g. Windows or virtual FS)
        }
    }

    private static void backupCorruptFileQuietly(@Nullable Path target) {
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
