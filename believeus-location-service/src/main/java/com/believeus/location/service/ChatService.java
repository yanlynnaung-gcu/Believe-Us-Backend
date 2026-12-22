package com.believeus.location.service;

import com.believeus.location.entity.ChatMessageEntity;
import com.believeus.location.entity.UserEntity;
import com.believeus.location.model.dto.ChatMessageDto;
import com.believeus.location.repository.ChatMessageRepository;
import com.believeus.location.repository.UserRepository;
import com.believeus.location.websocket.SyncWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class ChatService {

    private static final int DEFAULT_PAGE_SIZE = 50;
    private static final int MAX_PAGE_SIZE = 100;

    private final ChatMessageRepository chatMessageRepository;
    private final UserRepository userRepository;
    private final SyncWebSocketHandler syncWebSocketHandler;
    private final FirebaseMessagingService firebaseMessagingService;
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    public List<ChatMessageDto> getMessages(String coupleSpaceId) {
        return getMessages(coupleSpaceId, 0, DEFAULT_PAGE_SIZE);
    }

    @Transactional(readOnly = true)
    public List<ChatMessageDto> getMessages(String coupleSpaceId, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);
        return chatMessageRepository
                .findByCoupleSpaceIdOrderByCreatedAtDesc(coupleSpaceId, PageRequest.of(safePage, safeSize))
                .stream()
                .map(entity -> ChatMessageDto.fromEntity(entity, objectMapper))
                .toList();
    }

    @Transactional
    public ChatMessageDto sendMessage(ChatMessageDto dto) {
        String msgId = dto.getId() != null && !dto.getId().isBlank()
                ? dto.getId()
                : "msg_" + UUID.randomUUID().toString().substring(0, 8);

        LocalDateTime now = dto.getCreatedAt() != null ? dto.getCreatedAt() : LocalDateTime.now();

        String waveformsJson = null;
        if (dto.getWaveformSamples() != null) {
            try {
                waveformsJson = objectMapper.writeValueAsString(dto.getWaveformSamples());
            } catch (Exception ignored) {}
        }

        String giftJson = null;
        if (dto.getGiftData() != null) {
            try {
                giftJson = objectMapper.writeValueAsString(dto.getGiftData());
            } catch (Exception ignored) {}
        }

        // Sanitize audioPath if present (strips any invalid file:// prefixes)
        String audioPath = dto.getAudioPath();
        if (audioPath != null && !audioPath.isBlank()) {
            audioPath = audioPath.trim();
            if (audioPath.startsWith("file:///uploads/")) {
                audioPath = audioPath.substring("file://".length());
            } else if (audioPath.startsWith("file://uploads/")) {
                audioPath = audioPath.substring("file://".length());
            }
        }

        ChatMessageEntity entity = ChatMessageEntity.builder()
                .id(msgId)
                .senderId(dto.getSenderId())
                .receiverId(dto.getReceiverId())
                .coupleSpaceId(dto.getCoupleSpaceId())
                .type(dto.getType() != null ? dto.getType().toLowerCase() : "text")
                .text(dto.getText())
                .audioPath(audioPath)
                .audioDurationSeconds(dto.getAudioDurationSeconds())
                .waveformSamplesJson(waveformsJson)
                .giftDataJson(giftJson)
                .createdAt(now)
                .isRead(false)
                .build();

        ChatMessageEntity saved = chatMessageRepository.save(entity);
        ChatMessageDto result = ChatMessageDto.fromEntity(saved, objectMapper);

        syncWebSocketHandler.broadcastToCoupleTopic(dto.getCoupleSpaceId(), "chat", "CHAT_MESSAGE", result);

        // Calculate and broadcast recipient's unread message count once to couple space
        long unreadCount = chatMessageRepository.countByCoupleSpaceIdAndReceiverIdAndIsReadFalse(
                dto.getCoupleSpaceId(),
                dto.getReceiverId()
        );
        Map<String, Object> unreadPayload = Map.of(
                "coupleSpaceId", dto.getCoupleSpaceId(),
                "receiverId", dto.getReceiverId(),
                "unreadCount", unreadCount
        );
        syncWebSocketHandler.broadcastToCoupleTopic(dto.getCoupleSpaceId(), "chat", "CHAT_UNREAD_COUNT", unreadPayload);

        // Send High-Priority FCM Push Notification to partner device
        String targetReceiverId = dto.getReceiverId();
        if (targetReceiverId == null || targetReceiverId.isBlank()) {
            targetReceiverId = userRepository.findById(dto.getSenderId())
                    .map(UserEntity::getPartnerId)
                    .orElse(null);
        }
        if (targetReceiverId != null && !targetReceiverId.isBlank()) {
            final String resolvedReceiverId = targetReceiverId;
            final String senderId = dto.getSenderId();
            final String msgText = dto.getText();
            final String msgType = dto.getType();
            PostCommitDispatcher.runAfterCommit(() ->
                    userRepository.findById(resolvedReceiverId).ifPresent(recipient -> {
                        String senderName = userRepository.findById(senderId)
                                .map(UserEntity::getDisplayName)
                                .orElse("My Love");
                        firebaseMessagingService.sendChatMessageNotification(
                                recipient,
                                senderName,
                                msgText,
                                msgType
                        );
                    })
            );
        }

        log.info("[Chat Broadcast] Type: '{}', Space: '{}', Sender: '{}', Unread: {}",
                result.getType(), result.getCoupleSpaceId(), result.getSenderId(), unreadCount);

        return result;
    }

    @Transactional(readOnly = true)
    public long getUnreadCount(String coupleSpaceId, String receiverId) {
        return chatMessageRepository.countByCoupleSpaceIdAndReceiverIdAndIsReadFalse(coupleSpaceId, receiverId);
    }

    @Transactional
    public long markMessagesAsRead(String coupleSpaceId, String receiverId) {
        int marked = chatMessageRepository.markAllAsReadByCoupleSpaceAndReceiver(coupleSpaceId, receiverId);

        Map<String, Object> zeroCountPayload = Map.of(
                "coupleSpaceId", coupleSpaceId,
                "receiverId", receiverId,
                "unreadCount", 0L
        );
        syncWebSocketHandler.broadcastToCoupleTopic(coupleSpaceId, "chat", "CHAT_UNREAD_COUNT", zeroCountPayload);
        syncWebSocketHandler.broadcastToCoupleTopic(coupleSpaceId, "chat", "MESSAGES_READ", Map.of(
                "coupleSpaceId", coupleSpaceId,
                "readBy", receiverId,
                "readCount", marked
        ));

        log.info("[Chat Read] Marked {} messages as read for user '{}' in space '{}'",
                marked, receiverId, coupleSpaceId);
        return marked;
    }
}
