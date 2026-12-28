package com.zenmanage.sdk.cache;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.time.Clock;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * Filesystem-backed cache backend.
 */
public final class FileSystemCache implements Cache {
    private static final String EXTENSION = ".json";
    private static final String UNFINISHED_EXTENSION = EXTENSION + ".tmp";

    private final Path cacheDirectory;
    private final Clock clock;

    public FileSystemCache(String cacheDirectory) {
        this(Path.of(cacheDirectory));
    }

    public FileSystemCache(Path cacheDirectory) {
        this(cacheDirectory, Clock.systemUTC());
    }

    /** With another clock, for tests. */
    FileSystemCache(Path cacheDirectory, Clock clock) {
        this.cacheDirectory = cacheDirectory;
        this.clock = clock;
        ensureDirectoryExists();
    }

    @Override
    public Optional<String> get(String key) {
        Path filePath = cacheFilePath(key);
        if (!Files.exists(filePath)) {
            return Optional.empty();
        }

        // A file that has expired or can't be read stays until the next set() replaces it. Another process may
        // have just done that, and deleting it here would cost the new value.
        try {
            String content = Files.readString(filePath, StandardCharsets.UTF_8);
            int separator = content.indexOf('\n');
            if (separator < 0 || Long.parseLong(content.substring(0, separator)) < clock.millis()) {
                return Optional.empty();
            }

            return Optional.of(content.substring(separator + 1));
        } catch (IOException | NumberFormatException exception) {
            return Optional.empty();
        }
    }

    /**
     * Saves a value. It is written to a file next to the old one, which then takes its place, so a process that
     * reads at the same moment gets the old value or the new one, never half of it.
     */
    @Override
    public void set(String key, String value, long ttlSeconds) {
        Path filePath = cacheFilePath(key);
        String content = Expiry.after(ttlSeconds, clock) + "\n" + value;
        Path newPath = cacheDirectory.resolve(encoded(key) + "." + UUID.randomUUID() + UNFINISHED_EXTENSION);

        try {
            copyAccess(filePath, newPath);
            Files.writeString(newPath, content, StandardCharsets.UTF_8);
            Files.move(newPath, filePath, StandardCopyOption.ATOMIC_MOVE);
        } catch (AccessDeniedException | AtomicMoveNotSupportedException exception) {
            // Windows may not replace a file that another process has open, and a directory can be read-only
            // while the file is not.
            deleteFile(newPath);
            writeInPlace(filePath, content);
        } catch (IOException exception) {
            // Best effort cache. A full disk doesn't cost the old value.
            deleteFile(newPath);
        }
    }

    @Override
    public boolean has(String key) {
        return get(key).isPresent();
    }

    @Override
    public void delete(String key) {
        deleteFile(cacheFilePath(key));
    }

    @Override
    public void clear() {
        if (!Files.exists(cacheDirectory)) {
            return;
        }

        try (var paths = Files.list(cacheDirectory)) {
            paths
                .filter(path -> isCacheFile(path.getFileName().toString()))
                .forEach(FileSystemCache::deleteFile);
        } catch (IOException exception) {
            // Best effort cache.
        }
    }

    private void ensureDirectoryExists() {
        try {
            Files.createDirectories(cacheDirectory);
        } catch (IOException ignored) {
            // Best effort cache.
        }
    }

    /**
     * Makes an empty file that the same users can read and write as the old one, as far as this process may do
     * that. Two processes that share a cache can run as different users.
     */
    private static void copyAccess(Path oldPath, Path newPath) throws IOException {
        PosixFileAttributeView oldFile = Files.getFileAttributeView(oldPath, PosixFileAttributeView.class);
        if (oldFile == null || !Files.exists(oldPath)) {
            return;
        }

        Files.createFile(newPath);
        PosixFileAttributeView newFile = Files.getFileAttributeView(newPath, PosixFileAttributeView.class);
        try {
            PosixFileAttributes access = oldFile.readAttributes();
            newFile.setPermissions(access.permissions());
            newFile.setGroup(access.group());
            newFile.setOwner(access.owner());
        } catch (IOException exception) {
            // Only root can give a file away, and not every file system has permissions.
        }
    }

    private static void writeInPlace(Path filePath, String content) {
        try {
            Files.writeString(filePath, content, StandardCharsets.UTF_8);
        } catch (IOException exception) {
            // Best effort cache.
        }
    }

    private static void deleteFile(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException exception) {
            // Best effort cache.
        }
    }

    private static boolean isCacheFile(String name) {
        return name.endsWith(EXTENSION) || name.endsWith(UNFINISHED_EXTENSION);
    }

    private Path cacheFilePath(String key) {
        return cacheDirectory.resolve(encoded(key) + EXTENSION);
    }

    private static String encoded(String key) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(key.getBytes(StandardCharsets.UTF_8));
    }
}
