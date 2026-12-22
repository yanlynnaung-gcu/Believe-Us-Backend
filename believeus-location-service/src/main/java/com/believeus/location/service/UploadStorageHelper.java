package com.believeus.location.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Shared validation and safe disk-storage helper for multipart image and audio uploads.
 */
@Slf4j
public final class UploadStorageHelper {

    private static final Set<String> ALLOWED_IMAGE_EXTENSIONS = Set.of("jpg", "jpeg", "png", "webp", "gif");
    private static final Set<String> ALLOWED_AUDIO_EXTENSIONS = Set.of("m4a", "mp3", "wav", "ogg", "aac", "mp4");
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("[^a-zA-Z0-9_-]");

    private UploadStorageHelper() {}

    public static String saveValidatedImage(MultipartFile file, Path baseDir, String ownerId, String urlPrefix) throws IOException {
        String ext = validateExtensionAndMime(file, ALLOWED_IMAGE_EXTENSIONS, "image/", "image/svg+xml", "image");
        String safeOwner = sanitizeId(ownerId);
        String filename = safeOwner + "_" + System.currentTimeMillis() + "." + ext;
        writeSafely(file, baseDir, filename);
        return urlPrefix + "/" + filename;
    }

    public static String saveValidatedAudio(MultipartFile file, Path baseDir, String filenamePrefix, String urlPrefix) throws IOException {
        String ext = validateExtensionAndMime(file, ALLOWED_AUDIO_EXTENSIONS, "audio/", null, "audio");
        String safePrefix = sanitizeId(filenamePrefix);
        String filename = safePrefix + "_" + System.currentTimeMillis() + "." + ext;
        writeSafely(file, baseDir, filename);
        return urlPrefix + "/" + filename;
    }

    public static void deletePreviousFile(String previousUrl, String expectedPrefix, Path baseDir) {
        if (previousUrl == null || previousUrl.isBlank() || !previousUrl.startsWith(expectedPrefix + "/")) {
            return;
        }
        String fileName = previousUrl.substring(expectedPrefix.length() + 1);
        if (fileName.isBlank() || fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) {
            return;
        }
        try {
            Path normalizedBase = baseDir.toAbsolutePath().normalize();
            Path target = normalizedBase.resolve(fileName).normalize();
            if (target.startsWith(normalizedBase)) {
                Files.deleteIfExists(target);
            }
        } catch (IOException e) {
            log.warn("[Upload Cleanup] Failed to remove old file '{}': {}", previousUrl, e.getMessage());
        }
    }

    private static String validateExtensionAndMime(
            MultipartFile file,
            Set<String> allowedExtensions,
            String requiredMimePrefix,
            String forbiddenMime,
            String kindLabel) {
        String originalFilename = file.getOriginalFilename();
        String ext = "";
        if (originalFilename != null && originalFilename.contains(".")) {
            ext = originalFilename.substring(originalFilename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT).trim();
        }
        if (ext.isEmpty() || !allowedExtensions.contains(ext)) {
            throw new IllegalArgumentException(
                    "Unsupported " + kindLabel + " file extension. Allowed: " + allowedExtensions);
        }

        String contentType = file.getContentType();
        if (contentType != null && !contentType.isBlank()) {
            String normalizedMime = contentType.toLowerCase(Locale.ROOT).trim();
            if (forbiddenMime != null && normalizedMime.startsWith(forbiddenMime)) {
                throw new IllegalArgumentException("Unsupported " + kindLabel + " MIME type: " + contentType);
            }
            boolean isAllowedOctet = "audio".equals(kindLabel) && normalizedMime.startsWith("application/octet-stream");
            boolean isAllowedMp4Video = "audio".equals(kindLabel) && normalizedMime.startsWith("video/mp4");
            if (!normalizedMime.startsWith(requiredMimePrefix) && !isAllowedOctet && !isAllowedMp4Video) {
                throw new IllegalArgumentException("Invalid " + kindLabel + " MIME type: " + contentType);
            }
        }

        return ext;
    }

    private static void writeSafely(MultipartFile file, Path baseDir, String filename) throws IOException {
        Path normalizedBase = baseDir.toAbsolutePath().normalize();
        Files.createDirectories(normalizedBase);
        Path targetPath = normalizedBase.resolve(filename).normalize();
        if (!targetPath.startsWith(normalizedBase)) {
            throw new SecurityException("Invalid upload destination path.");
        }
        try (InputStream in = file.getInputStream()) {
            Files.copy(in, targetPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String sanitizeId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "file";
        }
        String sanitized = SAFE_ID_PATTERN.matcher(raw).replaceAll("");
        return sanitized.isEmpty() ? "file" : sanitized;
    }
}
