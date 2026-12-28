package com.zenmanage.sdk.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

class FileSystemCacheTest {
    @Test
    void writesAndReadsValue() throws IOException {
        Path dir = Files.createTempDirectory("zm-cache");
        FileSystemCache cache = new FileSystemCache(dir);

        cache.set("key", "value", 20);
        assertTrue(cache.get("key").isPresent());
        assertEquals("value", cache.get("key").orElseThrow());

        cache.clear();
        assertFalse(cache.has("key"));
    }

    @Test
    void clearClosesTheDirectoryStream() throws IOException {
        // Regression test for a file-descriptor leak: clear() previously called
        // Files.list() without try-with-resources, so the returned stream (and the
        // directory handle backing it) was never closed. Stream.onClose() lets us
        // observe closure without depending on JDK-internal stream implementation
        // details.
        Path dir = Files.createTempDirectory("zm-cache");
        FileSystemCache cache = new FileSystemCache(dir);

        AtomicBoolean streamClosed = new AtomicBoolean(false);
        Stream<Path> trackedStream = Stream.<Path>of(dir.resolve("nonexistent.json")).onClose(() -> streamClosed.set(true));

        try (MockedStatic<Files> mockedFiles = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            mockedFiles.when(() -> Files.list(dir)).thenReturn(trackedStream);
            cache.clear();
        }

        assertTrue(streamClosed.get(), "Files.list() stream should be closed after clear()");
    }

    @Test
    void aReaderNeverSeesHalfAValue(@TempDir Path dir) throws Exception {
        FileSystemCache writer = new FileSystemCache(dir);
        FileSystemCache reader = new FileSystemCache(dir);
        // Large enough to be written in several steps.
        String[] values = {"a".repeat(3_000_000), "b".repeat(2_000_000)};
        writer.set("key", values[0], 60);
        AtomicBoolean stop = new AtomicBoolean();
        Thread writing = new Thread(() -> {
            for (int i = 1; !stop.get(); i++) {
                writer.set("key", values[i % 2], 60);
            }
        });
        writing.start();

        try {
            for (int i = 0; i < 300; i++) {
                String value = reader.get("key").orElse("");
                assertTrue(value.equals(values[0]) || value.equals(values[1]), "read " + value.length() + " characters");
            }
        } finally {
            stop.set(true);
            writing.join();
        }
    }

    @Test
    void setLeavesOneFileAndClearRemovesUnfinishedOnes(@TempDir Path dir) throws IOException {
        FileSystemCache cache = new FileSystemCache(dir);
        cache.set("key", "one", 60);
        cache.set("key", "two", 60);
        assertEquals(1, names(dir).size());
        assertEquals("two", cache.get("key").orElseThrow());

        Files.writeString(dir.resolve("a2V5.0b5c.json.tmp"), "left by a process that was killed");
        Files.writeString(dir.resolve("notes.txt"), "not ours");
        cache.clear();
        assertEquals(List.of("notes.txt"), names(dir));
    }

    @Test
    void aNewValueKeepsTheAccessOfTheOldFile(@TempDir Path dir) throws IOException {
        assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        FileSystemCache cache = new FileSystemCache(dir);
        Path plain = Files.writeString(dir.resolve("plain"), "x");
        cache.set("key", "one", 60);
        Path file = dir.resolve("a2V5.json");
        assertEquals(Files.getPosixFilePermissions(plain), Files.getPosixFilePermissions(file));

        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw----"));
        cache.set("key", "two", 60);
        assertEquals("rw-rw----", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        assertEquals("two", cache.get("key").orElseThrow());
    }

    @Test
    void aFileInAReadOnlyDirectoryIsStillWritten(@TempDir Path dir) throws IOException {
        assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        FileSystemCache cache = new FileSystemCache(dir);
        cache.set("key", "one", 60);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            cache.set("key", "two", 60);
            assertEquals("two", cache.get("key").orElseThrow());
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void readingAnOldOrUnreadableFileDoesNotDeleteIt(@TempDir Path dir) throws IOException {
        // Another process may have replaced it since it was read.
        FileSystemCache cache = new FileSystemCache(dir);
        Path file = dir.resolve("a2V5.json");
        for (String content : List.of("", "half a fi", "x\nvalue", "1\nexpired")) {
            Files.writeString(file, content);
            assertFalse(cache.get("key").isPresent());
            assertTrue(Files.exists(file));
        }
        cache.set("key", "value", 60);
        assertEquals("value", cache.get("key").orElseThrow());
    }

    @Test
    void aLifetimeThatIsTooLongForTheClockIsForever(@TempDir Path dir) {
        for (Cache cache : List.of(new FileSystemCache(dir), new InMemoryCache())) {
            cache.set("key", "value", Long.MAX_VALUE);
            assertTrue(cache.has("key"));
            cache.set("key", "value", Long.MIN_VALUE);
            assertFalse(cache.has("key"));
        }
    }

    private static List<String> names(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(path -> path.getFileName().toString()).toList();
        }
    }
}
