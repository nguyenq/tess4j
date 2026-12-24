/**
 * Copyright @ 2014 Quan Nguyen
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package net.sourceforge.tess4j.util;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.function.IOSupplier;
import org.jboss.vfs.VFS;
import org.jboss.vfs.VirtualFile;
import org.slf4j.LoggerFactory;

import com.sun.jna.Native;
import com.sun.jna.Platform;

import net.sourceforge.tess4j.TessAPI;

/**
 * Loads native libraries from JAR or project folder.
 *
 * @author O.J. Sousa Rodrigues
 * @author Quan Nguyen
 * @author itsura
 * @author Noureddin Lutfi
 */
public class LoadLibs {

    private static final String VFS_PROTOCOL = "vfs";
    private static final String JNA_LIBRARY_PATH = "jna.library.path";

    /**
     * Native library name.
     */
    public static final String LIB_NAME = "libtesseract556";
    public static final String LIB_NAME_NON_WIN = "tesseract";

    private static final org.slf4j.Logger logger = LoggerFactory.getLogger(new LoggHelper().toString());

    private static final int MAX_TEMP_DIR_ATTEMPTS = 10;

    /**
     * Account running this JVM, set when the temp directory is created.
     */
    private static UserPrincipal tempDirOwner;

    /**
     * Private extraction directory of this JVM, accessible by the current user
     * only, or <code>null</code> if it could not be created.
     */
    public static final String TESS4J_TEMP_DIR = createTempDir();

    static {
        System.setProperty("jna.encoding", "UTF8");
        String resourcePrefix = Platform.RESOURCE_PREFIX;
        File targetTempFolder = extractTessResources(resourcePrefix);
        if (targetTempFolder != null && targetTempFolder.exists()) {
            String userCustomizedPath = System.getProperty(JNA_LIBRARY_PATH);
            if (null == userCustomizedPath || userCustomizedPath.isEmpty()) {
                System.setProperty(JNA_LIBRARY_PATH, targetTempFolder.getPath());
            } else {
                System.setProperty(JNA_LIBRARY_PATH, userCustomizedPath + File.pathSeparator + targetTempFolder.getPath());
            }
        }

        // Load for homebrew MacOS ARM
        if (Platform.isMac() && Platform.isARM()) {
            String userCustomizedPath = System.getProperty(JNA_LIBRARY_PATH);
            if (null == userCustomizedPath || userCustomizedPath.isEmpty()) {
                System.setProperty(JNA_LIBRARY_PATH, "/opt/homebrew/lib");
            } else {
                System.setProperty(JNA_LIBRARY_PATH, userCustomizedPath + File.pathSeparator + "/opt/homebrew/lib");
            }
        }
    }

    /**
     * Loads Tesseract library via JNA.
     *
     * @return TessAPI instance being loaded using
     * <code>Native.loadLibrary()</code>.
     */
    public static TessAPI getTessAPIInstance() {
        return (TessAPI) Native.load(getTesseractLibName(), TessAPI.class);
    }

    /**
     * Gets native library name.
     *
     * @return the name of the tesseract library to be loaded using the
     * <code>Native.register()</code>.
     */
    public static String getTesseractLibName() {
        return Platform.isWindows() ? LIB_NAME : LIB_NAME_NON_WIN;
    }

    /**
     * Extracts tesseract resources to temp folder. Files already extracted by
     * this JVM are reused.
     *
     * @param resourceName name of file or directory
     * @return target path, which could be file or directory, or
     * <code>null</code> if no secure temp folder is available
     */
    public static synchronized File extractTessResources(String resourceName) {
        if (TESS4J_TEMP_DIR == null) {
            return null;
        }

        try {
            ensureTempDirIsPrivate();
        } catch (IOException e) {
            logger.warn("The temp directory cannot be used", e);
            return null;
        }

        File targetPath = new File(TESS4J_TEMP_DIR, resourceName);

        try {
            Enumeration<URL> resources = LoadLibs.class.getClassLoader().getResources(resourceName);
            while (resources.hasMoreElements()) {
                URL resourceUrl = resources.nextElement();
                copyResources(resourceUrl, targetPath);
            }
        } catch (IOException | URISyntaxException e) {
            logger.warn(e.getMessage(), e);
        }

        return targetPath;
    }

    /**
     * Copies resources to target folder.
     *
     * @param resourceUrl
     * @param targetPath
     * @return
     */
    static void copyResources(URL resourceUrl, File targetPath) throws IOException, URISyntaxException {
        if (resourceUrl == null) {
            return;
        }

        URLConnection urlConnection = resourceUrl.openConnection();

        /**
         * Copy resources either from inside jar or from project folder.
         */
        if (urlConnection instanceof JarURLConnection jarURLConnection) {
            jarURLConnection.setUseCaches(false); // Do not close a JarFile shared with other code
            copyJarResourceToDirectory(jarURLConnection, targetPath);
        } else if (VFS_PROTOCOL.equals(resourceUrl.getProtocol())) {
            VirtualFile virtualFileOrFolder = VFS.getChild(resourceUrl.toURI());
            copyFromWarToFolder(virtualFileOrFolder, targetPath);
        } else {
            File file = FileUtils.toFile(resourceUrl); // decodes characters such as spaces
            if (file == null) {
                throw new IOException("Unsupported resource location: " + resourceUrl);
            }
            if (file.isDirectory()) {
                for (File resourceFile : FileUtils.listFiles(file, null, true)) {
                    File targetFile = targetPath.toPath().resolve(file.toPath().relativize(resourceFile.toPath())).toFile();
                    extractFile(() -> Files.newInputStream(resourceFile.toPath()), resourceFile.length(), targetFile);
                }
            } else {
                extractFile(() -> Files.newInputStream(file.toPath()), file.length(), targetPath);
            }
        }
    }

    /**
     * Copies resources from the jar file of the current thread and extract it
     * to the destination directory.
     *
     * @param jarConnection
     * @param destDir destination directory
     */
    static void copyJarResourceToDirectory(JarURLConnection jarConnection, File destDir) {
        try (JarFile jarFile = jarConnection.getJarFile()) {
            String jarConnectionEntryName = jarConnection.getEntryName();
            if (!jarConnectionEntryName.endsWith("/")) {
                jarConnectionEntryName += "/";
            }

            /**
             * Iterate all entries in the jar file.
             */
            for (Enumeration<JarEntry> e = jarFile.entries(); e.hasMoreElements();) {
                JarEntry jarEntry = e.nextElement();
                String jarEntryName = jarEntry.getName();

                /**
                 * Extract files only if they match the path.
                 */
                if (jarEntryName.startsWith(jarConnectionEntryName)) {
                    String filename = jarEntryName.substring(jarConnectionEntryName.length());
                    File targetFile = new File(destDir, filename);
                    if (!targetFile.toPath().normalize().startsWith(destDir.toPath().normalize())) {
                        throw new IOException("Entry is outside of the target folder: " + jarEntryName);
                    }

                    if (jarEntry.isDirectory()) {
                        targetFile.mkdirs();
                    } else {
                        extractFile(() -> jarFile.getInputStream(jarEntry), jarEntry.getSize(), targetFile);
                    }
                }
            }
        } catch (IOException e) {
            logger.warn(e.getMessage(), e);
        }
    }

    /**
     * Copies resources from WAR to target folder.
     *
     * @param virtualFileOrFolder
     * @param targetFolder
     * @throws IOException
     */
    static void copyFromWarToFolder(VirtualFile virtualFileOrFolder, File targetFolder) throws IOException {
        if (virtualFileOrFolder.isDirectory() && !virtualFileOrFolder.getName().contains(".")) {
            if (targetFolder.getName().equalsIgnoreCase(virtualFileOrFolder.getName())) {
                for (VirtualFile innerFileOrFolder : virtualFileOrFolder.getChildren()) {
                    copyFromWarToFolder(innerFileOrFolder, targetFolder);
                }
            } else {
                File innerTargetFolder = new File(targetFolder, virtualFileOrFolder.getName());
                innerTargetFolder.mkdir();
                for (VirtualFile innerFileOrFolder : virtualFileOrFolder.getChildren()) {
                    copyFromWarToFolder(innerFileOrFolder, innerTargetFolder);
                }
            }
        } else {
            File targetFile = new File(targetFolder, virtualFileOrFolder.getName());
            extractFile(virtualFileOrFolder::openStream, virtualFileOrFolder.getSize(), targetFile);
        }
    }

    /**
     * Extracts a single file and verifies that the content on disk matches its
     * source. A file already extracted with the same size is kept.
     *
     * @param source
     * @param size size of the source
     * @param targetFile
     * @throws IOException
     */
    private static void extractFile(IOSupplier<InputStream> source, long size, File targetFile) throws IOException {
        if (targetFile.isFile() && targetFile.length() == size) {
            return;
        }

        Path target = targetFile.toPath();
        Files.createDirectories(target.getParent());

        MessageDigest sourceDigest = newSha256();
        try (InputStream is = new DigestInputStream(source.get(), sourceDigest)) {
            Files.copy(is, target, StandardCopyOption.REPLACE_EXISTING);
        }

        if (!MessageDigest.isEqual(sourceDigest.digest(), computeSha256(target))) {
            Files.deleteIfExists(target);
            throw new IOException("Integrity check failed for " + target);
        }
    }

    private static byte[] computeSha256(Path file) throws IOException {
        MessageDigest digest = newSha256();
        byte[] buffer = new byte[8192];
        try (InputStream is = Files.newInputStream(file)) {
            int bytesRead;
            while ((bytesRead = is.read(buffer)) != -1) {
                digest.update(buffer, 0, bytesRead);
            }
        }
        return digest.digest();
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required on every Java platform", e);
        }
    }

    /**
     * Creates the extraction directory of this JVM and removes the ones left
     * behind by JVMs that have exited.
     *
     * @return directory path, or <code>null</code> if it could not be created
     */
    private static String createTempDir() {
        try {
            tempDirOwner = getCurrentUser();
            for (int i = 0; i < MAX_TEMP_DIR_ATTEMPTS; i++) {
                Path tempDir = Files.createTempDirectory(ReliableTempCleanup.JVM_PREFIX, ownerOnly(tempDirOwner));
                if (ReliableTempCleanup.registerForCleanup(tempDir)) {
                    ReliableTempCleanup.cleanupStaleDirectories(tempDir);
                    return tempDir.toString();
                }
            }
            throw new IOException("Other JVMs deleted every new temp directory");
        } catch (IOException e) {
            logger.warn("Could not create a secure temp directory; bundled resources will not be extracted", e);
            return null;
        }
    }

    /**
     * Creates the temp directory again if the system has cleaned it up, e.g. in
     * a JVM running for weeks, and rejects one that another user has created
     * under its name since then.
     *
     * @throws IOException if the directory is not private to this JVM
     */
    private static void ensureTempDirIsPrivate() throws IOException {
        Path tempDir = Path.of(TESS4J_TEMP_DIR);
        if (Files.notExists(tempDir, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(tempDir, ownerOnly(tempDirOwner));
            if (!ReliableTempCleanup.registerForCleanup(tempDir)) {
                throw new IOException("Another JVM deleted " + tempDir);
            }
        } else if (!ReliableTempCleanup.isOwnedDirectory(tempDir, tempDirOwner)) {
            throw new IOException("Another user replaced " + tempDir);
        }
    }

    /**
     * Gets the account running this JVM from the owner of a new file, because
     * "user.name" is not always a valid account name, e.g. in a Windows service.
     *
     * @return
     * @throws IOException
     */
    static UserPrincipal getCurrentUser() throws IOException {
        Path probe = Files.createTempFile(ReliableTempCleanup.JVM_PREFIX, null);
        try {
            return Files.getOwner(probe);
        } finally {
            Files.delete(probe);
        }
    }

    /**
     * Permissions with which a directory is created atomically, so that it is
     * never accessible by other users.
     *
     * @param owner
     * @return
     */
    private static FileAttribute<?> ownerOnly(UserPrincipal owner) {
        if (!Platform.isWindows()) {
            return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        }

        // 1. Build an ACL entry granting full control only to the owner, inherited by child files
        AclEntry ownerFullControl = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                .build();

        // 2. Wrap the single-entry list in a FileAttribute ("acl:acl")
        // Providing an explicit ACL automatically prevents inheriting parent folder permissions
        return new FileAttribute<List<AclEntry>>() {
            @Override
            public String name() {
                return "acl:acl";
            }

            @Override
            public List<AclEntry> value() {
                return Collections.singletonList(ownerFullControl);
            }
        };
    }
}
