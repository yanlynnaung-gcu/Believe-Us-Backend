package com.believeus.location.service;

import com.cloudinary.Cloudinary;
import com.cloudinary.utils.ObjectUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Shared validation, image compression, and Cloudinary upload helper
 * for user avatars, couple cover photos, and chat voice messages.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class UploadStorageHelper {

    public static final String FOLDER_AVATARS = "believeus/avatars";
    public static final String FOLDER_COVERS = "believeus/covers";
    public static final String FOLDER_AUDIO = "believeus/audio";

    private static final Set<String> ALLOWED_IMAGE_EXTENSIONS = Set.of("jpg", "jpeg", "png", "webp", "gif");
    private static final Set<String> ALLOWED_AUDIO_EXTENSIONS = Set.of("m4a", "mp3", "wav", "ogg", "aac", "mp4");
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("[^a-zA-Z0-9_-]");

    private final Cloudinary cloudinary;

    public record ProcessedImage(byte[] data, String contentType) {}

    public boolean isCloudinaryConfigured() {
        return cloudinary != null
                && cloudinary.config != null
                && cloudinary.config.cloudName != null
                && !cloudinary.config.cloudName.isBlank()
                && cloudinary.config.apiKey != null
                && !cloudinary.config.apiKey.isBlank()
                && cloudinary.config.apiSecret != null
                && !cloudinary.config.apiSecret.isBlank();
    }

    private void ensureCloudinaryConfigured() {
        if (!isCloudinaryConfigured()) {
            throw new IllegalStateException(
                    "Cloudinary is not configured. Please set CLOUDINARY_CLOUD_NAME, CLOUDINARY_API_KEY, and CLOUDINARY_API_SECRET.");
        }
    }

    /**
     * Validates, compresses, and uploads an image to Cloudinary and returns its HTTPS {@code secure_url}.
     */
    public String uploadImage(
            MultipartFile file,
            String folder,
            String ownerId,
            int maxDimension,
            float jpegQuality) throws IOException {
        ensureCloudinaryConfigured();
        ProcessedImage processed = validateAndCompressImage(file, maxDimension, jpegQuality);
        String publicId = sanitizeId(ownerId) + "_" + System.currentTimeMillis();

        @SuppressWarnings("unchecked")
        Map<String, Object> result = cloudinary.uploader().upload(
                processed.data(),
                ObjectUtils.asMap(
                        "folder", folder,
                        "public_id", publicId,
                        "resource_type", "image",
                        "overwrite", true
                )
        );
        return extractSecureUrl(result);
    }

    /**
     * Validates and uploads a voice message audio file to Cloudinary using {@code resource_type=auto}
     * and returns its HTTPS {@code secure_url}.
     */
    public String uploadAudio(
            MultipartFile file,
            String folder,
            String filenamePrefix) throws IOException {
        ensureCloudinaryConfigured();
        validateExtensionAndMime(file, ALLOWED_AUDIO_EXTENSIONS, "audio/", null, "audio");
        String publicId = sanitizeId(filenamePrefix) + "_" + System.currentTimeMillis();

        @SuppressWarnings("unchecked")
        Map<String, Object> result = cloudinary.uploader().upload(
                file.getBytes(),
                ObjectUtils.asMap(
                        "resource_type", "auto",
                        "folder", folder,
                        "public_id", publicId,
                        "overwrite", true
                )
        );
        return extractSecureUrl(result);
    }

    private static String extractSecureUrl(Map<String, Object> uploadResult) {
        if (uploadResult == null) {
            throw new IllegalStateException("Cloudinary upload returned an empty response.");
        }
        Object secureUrl = uploadResult.get("secure_url");
        if (secureUrl instanceof String url && !url.isBlank()) {
            return url;
        }
        Object fallbackUrl = uploadResult.get("url");
        if (fallbackUrl instanceof String url && !url.isBlank()) {
            return url.startsWith("http://") ? "https://" + url.substring("http://".length()) : url;
        }
        throw new IllegalStateException("Cloudinary upload did not return a secure_url.");
    }

    /**
     * Validates an uploaded image, optionally resizes it to fit within {@code maxDimension},
     * and compresses it as JPEG for fast upload and delivery.
     * Falls back safely to validated raw bytes if the JDK cannot decode the format (e.g., WebP).
     */
    public static ProcessedImage validateAndCompressImage(
            MultipartFile file,
            int maxDimension,
            float jpegQuality) throws IOException {
        String ext = validateExtensionAndMime(
                file, ALLOWED_IMAGE_EXTENSIONS, "image/", "image/svg+xml", "image");
        byte[] originalBytes = file.getBytes();
        String fallbackContentType = resolveImageContentType(ext, file.getContentType());

        try {
            BufferedImage source = ImageIO.read(new ByteArrayInputStream(originalBytes));
            if (source == null) {
                return new ProcessedImage(originalBytes, fallbackContentType);
            }

            int width = source.getWidth();
            int height = source.getHeight();
            boolean resized = false;
            int targetW = width;
            int targetH = height;

            if (width > maxDimension || height > maxDimension) {
                double scale = Math.min((double) maxDimension / width, (double) maxDimension / height);
                targetW = Math.max(1, (int) Math.round(width * scale));
                targetH = Math.max(1, (int) Math.round(height * scale));
                resized = true;
            }

            BufferedImage rgbImage = new BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = rgbImage.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, targetW, targetH);
                g.drawImage(source, 0, 0, targetW, targetH, null);
            } finally {
                g.dispose();
            }

            byte[] compressed = encodeJpeg(rgbImage, jpegQuality);
            if (compressed != null && (resized || compressed.length < originalBytes.length)) {
                return new ProcessedImage(compressed, "image/jpeg");
            }
            return new ProcessedImage(originalBytes, fallbackContentType);
        } catch (Exception e) {
            log.warn("[Image Compression] Falling back to original validated bytes ({}): {}",
                    fallbackContentType, e.getMessage());
            return new ProcessedImage(originalBytes, fallbackContentType);
        }
    }

    private static byte[] encodeJpeg(BufferedImage image, float quality) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            return null;
        }
        ImageWriter writer = writers.next();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (MemoryCacheImageOutputStream ios = new MemoryCacheImageOutputStream(baos)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(Math.max(0.1f, Math.min(1.0f, quality)));
            }
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }

    private static String resolveImageContentType(String ext, String rawContentType) {
        if (rawContentType != null && rawContentType.toLowerCase(Locale.ROOT).startsWith("image/")) {
            return rawContentType.toLowerCase(Locale.ROOT).trim();
        }
        return switch (ext) {
            case "png" -> "image/png";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            default -> "image/jpeg";
        };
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

    private static String sanitizeId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "file";
        }
        String sanitized = SAFE_ID_PATTERN.matcher(raw).replaceAll("");
        return sanitized.isEmpty() ? "file" : sanitized;
    }
}
