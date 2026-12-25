package com.believeus.location.controller;

import com.believeus.location.model.dto.CoupleSummaryResponse;
import com.believeus.location.security.SecurityContextUtil;
import com.believeus.location.service.PairingService;
import com.believeus.location.service.UploadStorageHelper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/v1/couples")
@CrossOrigin(originPatterns = "*", allowCredentials = "true")
@RequiredArgsConstructor
@Slf4j
public class CoupleController {

    private final PairingService pairingService;
    private final UploadStorageHelper uploadStorageHelper;

    private static final int COVER_MAX_DIMENSION = 1280;
    private static final float COVER_JPEG_QUALITY = 0.82f;

    @PostMapping(value = "/{coupleSpaceId}/cover-photo", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, String>> uploadCoverPhoto(
            @PathVariable String coupleSpaceId,
            @RequestParam("file") MultipartFile file) throws IOException {

        SecurityContextUtil.validateCoupleSpaceAccess(coupleSpaceId);

        if (file.isEmpty()) {
            throw new IllegalArgumentException("Cannot upload empty couple cover photo.");
        }

        String secureUrl = uploadStorageHelper.uploadImage(
                file,
                UploadStorageHelper.FOLDER_COVERS,
                coupleSpaceId,
                COVER_MAX_DIMENSION,
                COVER_JPEG_QUALITY
        );

        pairingService.updateCoverPhoto(coupleSpaceId, secureUrl, null, null);

        log.info("Uploaded couple cover photo to Cloudinary for {}: {}", coupleSpaceId, secureUrl);

        return ResponseEntity.ok(Map.of(
                "coverPhotoUrl", secureUrl
        ));
    }

    @GetMapping("/{coupleSpaceId}/cover-photo")
    public ResponseEntity<byte[]> getCoverPhoto(@PathVariable String coupleSpaceId) {
        UploadStorageHelper.ProcessedImage image = pairingService.getCoverPhotoImage(coupleSpaceId);
        if (image == null) {
            return ResponseEntity.notFound().build();
        }
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(image.contentType());
        } catch (Exception ignored) {
            mediaType = MediaType.IMAGE_JPEG;
        }
        return ResponseEntity.ok()
                .contentType(mediaType)
                .cacheControl(CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic().immutable())
                .body(image.data());
    }

    @GetMapping("/{coupleSpaceId}/summary")
    public ResponseEntity<CoupleSummaryResponse> getCoupleSummary(
            @PathVariable String coupleSpaceId,
            @RequestParam(value = "userId", required = false) String userId) {

        SecurityContextUtil.validateCoupleSpaceAccess(coupleSpaceId);
        String tokenUserId = SecurityContextUtil.getCurrentUserId();
        String effectiveUserId = tokenUserId != null ? tokenUserId : userId;

        return ResponseEntity.ok(pairingService.getCoupleSummary(coupleSpaceId, effectiveUserId));
    }

    @PutMapping("/{coupleSpaceId}/anniversary")
    public ResponseEntity<CoupleSummaryResponse> updateAnniversary(
            @PathVariable String coupleSpaceId,
            @RequestBody Map<String, Object> body) {

        SecurityContextUtil.validateCoupleSpaceAccess(coupleSpaceId);

        String dateStr = (String) body.get("anniversaryDate");
        if (dateStr == null) {
            dateStr = (String) body.get("startDate");
        }
        if (dateStr == null || dateStr.isBlank()) {
            throw new IllegalArgumentException("Anniversary date or start date is required.");
        }

        LocalDateTime parsedDate;
        try {
            if (dateStr.endsWith("Z")) {
                parsedDate = java.time.Instant.parse(dateStr).atZone(java.time.ZoneOffset.UTC).toLocalDateTime();
            } else if (dateStr.contains("T")) {
                parsedDate = LocalDateTime.parse(dateStr.substring(0, Math.min(dateStr.length(), 19)));
            } else {
                parsedDate = java.time.LocalDate.parse(dateStr).atStartOfDay();
            }
        } catch (Exception e) {
            log.error("Failed to parse anniversary date: {}", dateStr, e);
            throw new IllegalArgumentException("Invalid date format: " + dateStr);
        }

        CoupleSummaryResponse resp = pairingService.updateAnniversaryDate(coupleSpaceId, parsedDate);
        return ResponseEntity.ok(resp);
    }
}
