package ee.knx.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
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

    @Test
    void readObjectTreatsInvalidUtf8AsCorruptAndBacksUpFile(@TempDir Path dir) throws Exception {
        Path binaryCorrupt = dir.resolve("binary-corrupt.json");
        byte[] garbage = new byte[]{(byte) 0xFF, (byte) 0xFE, 0x7B, (byte) 0xC3, 0x28};
        Files.write(binaryCorrupt, garbage);

        AtomicJsonFile.ReadResult result = AtomicJsonFile.readObject(binaryCorrupt, "settings");
        assertEquals(AtomicJsonFile.ReadStatus.CORRUPT, result.status());
        assertTrue(result.isSafeToOverwrite(), "Invalid UTF-8 must be recoverable, not treated as IO_ERROR");
        assertNull(result.root());
        Path backup = dir.resolve("binary-corrupt.json.corrupt");
        assertTrue(Files.exists(backup), "Invalid UTF-8 file must be backed up to .corrupt");
        assertArrayEquals(garbage, Files.readAllBytes(backup));

        Path embeddedInvalidUtf8 = dir.resolve("embedded-bad-utf8.json");
        byte[] jsonWithBadByte = new byte[]{
                '{', '"', 'k', '"', ':', '"', 'v', (byte) 0xFF, '"', '}'
        };
        Files.write(embeddedInvalidUtf8, jsonWithBadByte);

        AtomicJsonFile.ReadResult embeddedResult = AtomicJsonFile.readObject(embeddedInvalidUtf8, "settings");
        assertEquals(AtomicJsonFile.ReadStatus.CORRUPT, embeddedResult.status());
        assertTrue(embeddedResult.isSafeToOverwrite());
        assertTrue(Files.exists(dir.resolve("embedded-bad-utf8.json.corrupt")));
    }

    @Test
    void readJsonLinesSkipsInvalidUtf8LinesAndPreservesValidLinesAndTornEofFlag(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("corrupt-lines.jsonl");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("{\"ts\":100,\"elutuba\":21.5}\n".getBytes(StandardCharsets.UTF_8));
        // Corrupted middle line with invalid UTF-8 bytes
        out.write("{\"ts\":200,\"bad\":\"".getBytes(StandardCharsets.UTF_8));
        out.write(new byte[]{(byte) 0xFF, (byte) 0xFE});
        out.write("\"}\n".getBytes(StandardCharsets.UTF_8));
        // Valid line with multi-byte UTF-8
        out.write("{\"ts\":300,\"room\":\"Vannituba 24°C\"}\n".getBytes(StandardCharsets.UTF_8));
        // Torn trailing line with truncated UTF-8 sequence and no trailing newline
        out.write("{\"ts\":400,\"elut".getBytes(StandardCharsets.UTF_8));
        out.write(new byte[]{(byte) 0xC3});
        Files.write(file, out.toByteArray());

        AtomicJsonFile.ReadLinesResult parsed = AtomicJsonFile.readJsonLines(file, "daily log");
        assertEquals(AtomicJsonFile.ReadStatus.OK, parsed.status());
        assertTrue(parsed.isReadable());
        assertTrue(parsed.missingTrailingNewline(), "Torn invalid-UTF-8 EOF must still report missing trailing newline");
        assertEquals(2, parsed.objects().size());
        assertEquals(100, parsed.objects().get(0).get("ts"));
        assertEquals(300, parsed.objects().get(1).get("ts"));
        assertEquals("Vannituba 24°C", parsed.objects().get(1).get("room"));
    }
}
