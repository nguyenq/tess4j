package net.sourceforge.tess4j.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;

import com.sun.jna.Platform;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

public class ReliableTempCleanupTest {

    @TempDir
    Path base;

    private Path currentDir;

    @BeforeEach
    public void createCurrentDir() throws IOException {
        currentDir = Files.createDirectory(base.resolve(ReliableTempCleanup.JVM_PREFIX + "current"));
    }

    @Test
    public void deletesDirectoryWhoseLockIsFree() throws IOException {
        Path stale = createDir("tess4j_0_0_stale", true);
        ReliableTempCleanup.cleanupStaleDirectories(currentDir);
        assertFalse(Files.exists(stale));
    }

    @Test
    public void keepsDirectoriesOfThisJvm() throws IOException {
        Path sibling = createDir(ReliableTempCleanup.JVM_PREFIX + "otherClassLoader", true);
        ReliableTempCleanup.cleanupStaleDirectories(currentDir);
        assertTrue(Files.exists(sibling));
        assertTrue(Files.exists(currentDir));
    }

    @Test
    public void keepsDirectoryStillBeingCreated() throws IOException {
        Path starting = createDir("tess4j_0_0_starting", false);
        ReliableTempCleanup.cleanupStaleDirectories(currentDir);
        assertTrue(Files.exists(starting));
    }

    @Test
    public void deletesOldDirectoryWithoutLockFile() throws IOException {
        Path crashed = createDir("tess4j_0_0_crashed", false);
        Files.setLastModifiedTime(crashed, FileTime.from(Instant.now().minus(Duration.ofDays(1))));
        ReliableTempCleanup.cleanupStaleDirectories(currentDir);
        assertFalse(Files.exists(crashed));
    }

    /**
     * On Windows a loaded library cannot be deleted until its JVM has exited.
     * A read-only folder has the same effect here.
     */
    @Test
    public void retriesDirectoryThatCouldNotBeFullyDeleted() throws IOException {
        assumeFalse(Platform.isWindows());
        Path stale = createDir("tess4j_0_0_inUse", true);
        Path nativeDir = Files.createDirectory(stale.resolve("native"));
        Files.createFile(nativeDir.resolve("loaded.dll"));

        Files.setPosixFilePermissions(nativeDir, PosixFilePermissions.fromString("r-x------"));
        assumeFalse(Files.isWritable(nativeDir), "running as root");
        try {
            ReliableTempCleanup.cleanupStaleDirectories(currentDir);
            assertTrue(Files.exists(stale.resolve(".in_use.lock")));
        } finally {
            Files.setPosixFilePermissions(nativeDir, PosixFilePermissions.fromString("rwx------"));
        }

        ReliableTempCleanup.cleanupStaleDirectories(currentDir);
        assertFalse(Files.exists(stale));
    }

    private Path createDir(String name, boolean withLockFile) throws IOException {
        Path dir = Files.createDirectory(base.resolve(name));
        if (withLockFile) {
            Files.createFile(dir.resolve(".in_use.lock"));
        }
        return dir;
    }
}
