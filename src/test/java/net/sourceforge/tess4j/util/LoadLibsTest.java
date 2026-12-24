package net.sourceforge.tess4j.util;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import com.sun.jna.Platform;

import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

public class LoadLibsTest {

    @Test
    public void tempDirIsNotPredictable() {
        assertNotEquals(new File(System.getProperty("java.io.tmpdir"), "tess4j"), new File(LoadLibs.TESS4J_TEMP_DIR));
    }

    @Test
    public void tempDirIsAccessibleByOwnerOnly() throws IOException {
        assumeFalse(Platform.isWindows());
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(Path.of(LoadLibs.TESS4J_TEMP_DIR))));
    }

    @Test
    public void currentUserDoesNotDependOnUserNameProperty() throws IOException {
        String userName = System.setProperty("user.name", "no_such_user");
        try {
            assertEquals(Files.getOwner(Path.of(LoadLibs.TESS4J_TEMP_DIR)), LoadLibs.getCurrentUser());
        } finally {
            System.setProperty("user.name", userName);
        }
    }

    @Test
    public void tempDirRemovedBySystemIsCreatedAgain() throws IOException {
        assumeFalse(Platform.isWindows()); // loaded libraries cannot be deleted
        FileUtils.deleteDirectory(new File(LoadLibs.TESS4J_TEMP_DIR));
        assertTrue(LoadLibs.extractTessResources("com/sun/jna/win32-x86-64").exists());
        tempDirIsAccessibleByOwnerOnly();
    }

    @Test
    public void tempDirReplacedByAnotherUserIsNotUsed(@TempDir Path dir) throws IOException {
        assumeFalse(Platform.isWindows());
        Path tempDir = Path.of(LoadLibs.TESS4J_TEMP_DIR);
        Path original = Files.move(tempDir, dir.resolve("original"));
        try {
            Files.createSymbolicLink(tempDir, Files.createDirectory(dir.resolve("other")));
            assertNull(LoadLibs.extractTessResources("com/sun/jna/win32-x86-64"));
        } finally {
            Files.deleteIfExists(tempDir);
            Files.move(original, tempDir);
        }
    }

    @Test
    public void extractedFileMatchesResource() throws IOException {
        File folder = LoadLibs.extractTessResources("tessdata");
        try (InputStream is = LoadLibs.class.getResourceAsStream("/tessdata/pdf.ttf")) {
            assertArrayEquals(is.readAllBytes(), Files.readAllBytes(folder.toPath().resolve("pdf.ttf")));
        }
    }

    @Test
    public void repeatedExtractionReusesFiles() throws IOException {
        File first = LoadLibs.extractTessResources("tessdata");
        Path file = first.toPath().resolve("pdf.ttf");
        FileTime marker = FileTime.fromMillis(1_000_000_000_000L);
        Files.setLastModifiedTime(file, marker);

        assertEquals(first, LoadLibs.extractTessResources("tessdata"));
        assertEquals(marker, Files.getLastModifiedTime(file));
    }

    @Test
    public void filesAreExtractedFromFolderWithSpace(@TempDir Path dir) throws IOException, URISyntaxException {
        Path source = dir.resolve("my app").resolve("data");
        Files.createDirectories(source.resolve("sub"));
        Files.write(source.resolve("sub").resolve("data.txt"), new byte[]{1, 2, 3});

        Path target = dir.resolve("out").resolve("data");
        LoadLibs.copyResources(source.toUri().toURL(), target.toFile());
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(target.resolve("sub").resolve("data.txt")));
    }

    @Test
    public void jarEntriesAreExtracted(@TempDir Path dir) throws IOException {
        Path target = dir.resolve("out").resolve("native");
        LoadLibs.copyJarResourceToDirectory(openJar(dir, "native/sub/lib.so"), target.toFile());
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(target.resolve("sub").resolve("lib.so")));
    }

    @Test
    public void jarFileUsedByOtherCodeStaysOpen() throws IOException {
        String resource = "com/sun/jna/win32-x86-64"; // any folder inside a JAR
        URL url = LoadLibs.class.getClassLoader().getResource(resource);
        JarFile shared = ((JarURLConnection) url.openConnection()).getJarFile();
        assertTrue(LoadLibs.extractTessResources(resource).exists());
        assertDoesNotThrow(shared::entries);
    }

    @Test
    public void jarEntryCannotEscapeTargetFolder(@TempDir Path dir) throws IOException {
        Path target = dir.resolve("out").resolve("native");
        LoadLibs.copyJarResourceToDirectory(openJar(dir, "native/../../escaped.so"), target.toFile());
        assertFalse(Files.exists(dir.resolve("escaped.so")));
    }

    private static JarURLConnection openJar(Path dir, String entryName) throws IOException {
        Path jar = dir.resolve("test.jar");
        try (OutputStream os = Files.newOutputStream(jar); JarOutputStream jos = new JarOutputStream(os)) {
            jos.putNextEntry(new JarEntry("native/"));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry(entryName));
            jos.write(new byte[]{1, 2, 3});
            jos.closeEntry();
        }
        URI jarUri = URI.create("jar:" + jar.toUri() + "!/native/");
        JarURLConnection connection = (JarURLConnection) jarUri.toURL().openConnection();
        connection.setUseCaches(false);
        return connection;
    }
}
