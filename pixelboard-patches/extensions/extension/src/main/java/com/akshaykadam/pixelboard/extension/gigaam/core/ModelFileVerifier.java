package com.akshaykadam.pixelboard.extension.gigaam.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * Verifies GigaAM v4 model files using exact byte size and streaming SHA-256 digests,
 * promotes verified {@code .part} files atomically with symlink checks,
 * and deletes model files safely.
 */
public final class ModelFileVerifier {
    public static final String PART_SUFFIX = ".part";

    private static final String SHA_256_ALGORITHM = "SHA-256";
    private static final int BUFFER_SIZE_BYTES = 1 << 16;
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();
    private static final int BYTE_MASK = 0xFF;
    private static final int LOW_NIBBLE_MASK = 0x0F;
    private static final int HEX_SHIFT = 4;

    private ModelFileVerifier() {
    }

    /** Computes lowercase hex SHA-256 for {@code file} using a 64 KiB streaming buffer. */
    public static String computeSha256(File file) throws IOException {
        if (file == null) {
            throw new IllegalArgumentException("file must not be null");
        }
        MessageDigest digest = newSha256Digest();
        try (InputStream stream = new FileInputStream(file)) {
            byte[] buffer = new byte[BUFFER_SIZE_BYTES];
            int bytesRead;
            while ((bytesRead = stream.read(buffer)) >= 0) {
                if (bytesRead > 0) {
                    digest.update(buffer, 0, bytesRead);
                }
            }
        }
        return toLowerHex(digest.digest());
    }

    /**
     * Checks whether every file in {@link GigaAmModelCatalog#V4_RNNT_FILES} exists in
     * {@code modelsDir} as a regular non-symlink file with the exact expected byte size.
     */
    public static boolean areAllFilesReady(File modelsDir) {
        return areAllFilesReady(modelsDir, GigaAmModelCatalog.V4_RNNT_FILES);
    }

    public static boolean areAllFilesReady(File modelsDir, List<GigaAmModelCatalog.ModelFileSpec> specs) {
        if (modelsDir == null || !modelsDir.isDirectory() || specs == null || specs.isEmpty()) {
            return false;
        }
        for (GigaAmModelCatalog.ModelFileSpec spec : specs) {
            File target = new File(modelsDir, spec.getName());
            Path path = target.toPath();
            if (Files.isSymbolicLink(path) || !target.isFile() || target.length() != spec.getExpectedBytes()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Verifies {@code file} is a regular non-symlink file matching {@code spec}'s exact
     * byte size and streaming SHA-256 digest.
     */
    public static boolean verifyFile(File file, GigaAmModelCatalog.ModelFileSpec spec) throws IOException {
        if (file == null || spec == null) {
            return false;
        }
        Path path = file.toPath();
        if (Files.isSymbolicLink(path) || !file.isFile()) {
            return false;
        }
        if (file.length() != spec.getExpectedBytes()) {
            return false;
        }
        return computeSha256(file).equalsIgnoreCase(spec.getSha256());
    }

    /**
     * Verifies {@code partFile} (rejecting symlinks) by size and SHA-256 and promotes it
     * atomically to {@code targetFile}. Deletes {@code partFile} on size or checksum mismatch.
     */
    public static boolean promotePartFile(
            File partFile,
            File targetFile,
            GigaAmModelCatalog.ModelFileSpec spec
    ) throws IOException {
        if (partFile == null || targetFile == null || spec == null) {
            return false;
        }
        Path partPath = partFile.toPath();
        if (Files.isSymbolicLink(partPath) || !partFile.isFile()) {
            return false;
        }
        if (partFile.length() != spec.getExpectedBytes()) {
            deleteFileQuietly(partFile);
            return false;
        }
        if (!computeSha256(partFile).equalsIgnoreCase(spec.getSha256())) {
            deleteFileQuietly(partFile);
            return false;
        }
        File parent = targetFile.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            return false;
        }
        moveAtomicallyWithFallback(partPath, targetFile.toPath());
        return true;
    }

    /** Safely deletes all 4 GigaAM v4 model files and any corresponding {@code .part} files. */
    public static void deleteModelFiles(File modelsDir) {
        deleteModelFiles(modelsDir, GigaAmModelCatalog.V4_RNNT_FILES);
    }

    public static void deleteModelFiles(File modelsDir, List<GigaAmModelCatalog.ModelFileSpec> specs) {
        if (modelsDir == null || specs == null) {
            return;
        }
        for (GigaAmModelCatalog.ModelFileSpec spec : specs) {
            deleteFileQuietly(new File(modelsDir, spec.getName()));
            deleteFileQuietly(new File(modelsDir, spec.getName() + PART_SUFFIX));
        }
    }

    private static MessageDigest newSha256Digest() {
        try {
            return MessageDigest.getInstance(SHA_256_ALGORITHM);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", impossible);
        }
    }

    private static String toLowerHex(byte[] bytes) {
        char[] chars = new char[bytes.length * 2];
        for (int index = 0; index < bytes.length; index++) {
            int value = bytes[index] & BYTE_MASK;
            chars[index * 2] = HEX_DIGITS[value >>> HEX_SHIFT];
            chars[index * 2 + 1] = HEX_DIGITS[value & LOW_NIBBLE_MASK];
        }
        return new String(chars);
    }

    private static void moveAtomicallyWithFallback(Path source, Path target) throws IOException {
        try {
            Files.move(
                    source,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
            );
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteFileQuietly(File file) {
        try {
            Path path = file.toPath();
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(path);
            }
        } catch (IOException | SecurityException ignored) {
            // Best-effort cleanup matching ModelFileVerifier.kt semantics.
        }
    }
}
