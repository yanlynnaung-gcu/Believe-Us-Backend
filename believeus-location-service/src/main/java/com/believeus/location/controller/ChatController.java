package com.believeus.location.controller;

import com.believeus.location.model.dto.ChatMessageDto;
import com.believeus.location.security.SecurityContextUtil;
import com.believeus.location.service.ChatService;
import com.believeus.location.service.UploadStorageHelper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/chat")
@CrossOrigin(originPatterns = "*", allowCredentials = "true")
@RequiredArgsConstructor
@Slf4j
public class ChatController {

    private final ChatService chatService;
    private final UploadStorageHelper uploadStorageHelper;

    @PostMapping(value = {"/voice", "/upload-audio", "/audio"}, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadVoiceMessage(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "coupleSpaceId", required = false) String coupleSpaceId
    ) throws IOException {
        String tokenSpaceId = SecurityContextUtil.getCurrentCoupleSpaceId();
        String effectiveSpaceId = tokenSpaceId != null ? tokenSpaceId : coupleSpaceId;
        if (effectiveSpaceId != null && !effectiveSpaceId.isBlank()) {
            SecurityContextUtil.validateCoupleSpaceAccess(effectiveSpaceId);
        }

        if (file.isEmpty()) {
            throw new IllegalArgumentException("Cannot upload empty voice memo.");
        }

        String prefix = "voice_" + UUID.randomUUID().toString().substring(0, 8);
        String secureUrl = uploadStorageHelper.uploadAudio(
                file,
                UploadStorageHelper.FOLDER_AUDIO,
                prefix
        );
        int lastSlash = secureUrl.lastIndexOf('/');
        String filename = lastSlash >= 0 && lastSlash + 1 < secureUrl.length()
                ? secureUrl.substring(lastSlash + 1)
                : prefix;
        log.info("Uploaded voice audio file to Cloudinary: {}", secureUrl);

        return ResponseEntity.ok(Map.of(
                "audioUrl", secureUrl,
                "audioPath", secureUrl,
                "filename", filename
        ));
    }

    @GetMapping("/messages/{coupleSpaceId}")
    public ResponseEntity<List<ChatMessageDto>> getMessages(
            @PathVariable String coupleSpaceId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size
    ) {
        String tokenSpaceId = SecurityContextUtil.getCurrentCoupleSpaceId();
        String effectiveSpaceId = tokenSpaceId != null ? tokenSpaceId : coupleSpaceId;
        SecurityContextUtil.validateCoupleSpaceAccess(coupleSpaceId);
        return ResponseEntity.ok(chatService.getMessages(effectiveSpaceId, page, size));
    }

    @PostMapping("/messages")
    public ResponseEntity<ChatMessageDto> sendMessage(@RequestBody ChatMessageDto dto) {
        String currentUserId = SecurityContextUtil.getCurrentUserId();
        String currentSpaceId = SecurityContextUtil.getCurrentCoupleSpaceId();

        // Enforce sender identity and couple space isolation from verified token context
        if (currentUserId != null && !currentUserId.isBlank()) {
            dto.setSenderId(currentUserId);
        }
        if (currentSpaceId != null && !currentSpaceId.isBlank()) {
            dto.setCoupleSpaceId(currentSpaceId);
        }

        return ResponseEntity.ok(chatService.sendMessage(dto));
    }

    @GetMapping("/unread/{coupleSpaceId}")
    public ResponseEntity<Map<String, Object>> getUnreadCount(
            @PathVariable String coupleSpaceId,
            @RequestParam(required = false) String receiverId
    ) {
        SecurityContextUtil.validateCoupleSpaceAccess(coupleSpaceId);
        String currentUserId = SecurityContextUtil.getCurrentUserId();
        String effectiveReceiver = currentUserId != null ? currentUserId : receiverId;

        long count = chatService.getUnreadCount(coupleSpaceId, effectiveReceiver);
        return ResponseEntity.ok(Map.of(
                "coupleSpaceId", coupleSpaceId,
                "receiverId", effectiveReceiver != null ? effectiveReceiver : "",
                "unreadCount", count
        ));
    }

    @PostMapping("/read/{coupleSpaceId}")
    public ResponseEntity<Map<String, Object>> markMessagesAsRead(
            @PathVariable String coupleSpaceId,
            @RequestParam(required = false) String receiverId
    ) {
        SecurityContextUtil.validateCoupleSpaceAccess(coupleSpaceId);
        String currentUserId = SecurityContextUtil.getCurrentUserId();
        String effectiveReceiver = currentUserId != null ? currentUserId : receiverId;

        long marked = chatService.markMessagesAsRead(coupleSpaceId, effectiveReceiver);
        return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "markedReadCount", marked
        ));
    }
}
