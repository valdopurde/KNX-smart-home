package ee.knx.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class AtomicJsonFileTest {

    @Test
    void writeAndReadObjectRoundTrip(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("nested/data.json");
        AtomicJsonFile.write(file, "{\"name\":\"knx\",\"count\":42}");

        AtomicJsonFile.ReadResult result = AtomicJsonFile.readObject(file, "test data");
        assertEquals(AtomicJsonFile.ReadStatus.OK, result.status());
        assertTrue(result.isSafeToOverwrite());
        assertNotNull(result.root());
        assertEquals("knx", result.root().get("name"));
        assertEquals(42, result.root().get("count"));
    }

    @Test
    void readObjectHandlesMissingEmptyCorruptAndIoError(@TempDir Path dir) throws Exception {
        AtomicJsonFile.ReadResult missing = AtomicJsonFile.readObject(dir.resolve("missing.json"), "missing");
        assertEquals(AtomicJsonFile.ReadStatus.MISSING_OR_EMPTY, missing.status());
        assertTrue(missing.isSafeToOverwrite());
        assertNull(missing.root());

        Path emptyFile = dir.resolve("empty.json");
        Files.writeString(emptyFile, "   \n  ");
        AtomicJsonFile.ReadResult empty = AtomicJsonFile.readObject(emptyFile, "empty");
        assertEquals(AtomicJsonFile.ReadStatus.MISSING_OR_EMPTY, empty.status());
        assertTrue(empty.isSafeToOverwrite());

        Path corruptFile = dir.resolve("corrupt.json");
        Files.writeString(corruptFile, "{bad json");
        AtomicJsonFile.ReadResult corrupt = AtomicJsonFile.readObject(corruptFile, "corrupt");
        assertEquals(AtomicJsonFile.ReadStatus.CORRUPT, corrupt.status());
        assertTrue(corrupt.isSafeToOverwrite());
        assertTrue(Files.exists(dir.resolve("corrupt.json.corrupt")), "Corrupt JSON file must be backed up");

        Path arrayFile = dir.resolve("array.json");
        Files.writeString(arrayFile, "[1, 2, 3]");
        AtomicJsonFile.ReadResult notObject = AtomicJsonFile.readObject(arrayFile, "array");
        assertEquals(AtomicJsonFile.ReadStatus.CORRUPT, notObject.status());
        assertTrue(Files.exists(dir.resolve("array.json.corrupt")), "Non-object JSON file must be backed up");

        Path directoryAsFile = dir.resolve("unreadable-dir");
        Files.createDirectory(directoryAsFile);
        AtomicJsonFile.ReadResult ioError = AtomicJsonFile.readObject(directoryAsFile, "dir");
        assertEquals(AtomicJsonFile.ReadStatus.IO_ERROR, ioError.status());
        assertFalse(ioError.isSafeToOverwrite(), "I/O error must prevent overwriting existing file");
        assertFalse(Files.exists(dir.resolve("unreadable-dir.corrupt")));
    }

    @Test
    void appendCreatesFileAndAppendsSubsequentLines(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("nested/log-2026-12-14.jsonl");
        AtomicJsonFile.append(file, "{\"ts\":1}\n");
        AtomicJsonFile.append(file, "{\"ts\":2}\n");
        AtomicJsonFile.append(file, "");

        assertEquals("{\"ts\":1}\n{\"ts\":2}\n", Files.readString(file));
    }

    @Test
    void readJsonLinesAndListRegularFilesHandleTornLinesAndDirectories(@TempDir Path dir) throws Exception {
        AtomicJsonFile.ReadLinesResult missing =
                AtomicJsonFile.readJsonLines(dir.resolve("missing.jsonl"), "missing");
        assertEquals(AtomicJsonFile.ReadStatus.MISSING_OR_EMPTY, missing.status());
        assertTrue(missing.objects().isEmpty());
        assertFalse(missing.missingTrailingNewline());

        Path torn = dir.resolve("torn.jsonl");
        Files.writeString(torn, "{\"ts\":1}\n\n{bad}\n{\"ts\":2,\"partial");
        AtomicJsonFile.ReadLinesResult parsed = AtomicJsonFile.readJsonLines(torn, "torn");
        assertEquals(AtomicJsonFile.ReadStatus.OK, parsed.status());
        assertTrue(parsed.isReadable());
        assertTrue(parsed.missingTrailingNewline());
        assertEquals(1, parsed.objects().size());
        assertEquals(1, parsed.objects().get(0).get("ts"));

        Path subDir = dir.resolve("subdir");
        Files.createDirectory(subDir);
        AtomicJsonFile.ReadLinesResult ioError = AtomicJsonFile.readJsonLines(subDir, "dir");
        assertEquals(AtomicJsonFile.ReadStatus.IO_ERROR, ioError.status());
        assertFalse(ioError.isReadable());

        var regular = AtomicJsonFile.listRegularFiles(dir, "test");
        assertEquals(1, regular.size());
        assertEquals(torn.toAbsolutePath().normalize(), regular.get(0));
    }
}
