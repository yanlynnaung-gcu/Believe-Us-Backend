package com.believeus.location.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "believeus.redis.pubsub.enabled", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class RedisCoupleEventPublisher implements CoupleEventPublisher {

    public static final String NODE_ID = UUID.randomUUID().toString().substring(0, 8);
    public static final String ORIGIN_NODE_FIELD = "originNodeId";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Value("${believeus.redis.pubsub.channel:believeus.couple.events}")
    private String channel;

    @Override
    public void publish(String topic, Map<String, Object> envelope) {
        try {
            Map<String, Object> tagged = new HashMap<>(envelope);
            tagged.put(ORIGIN_NODE_FIELD, NODE_ID);
            String messageJson = objectMapper.writeValueAsString(tagged);
            redisTemplate.convertAndSend(channel, messageJson);
            log.debug("[Redis PubSub Dispatched] Topic: {}, Channel: {}, Origin: {}", topic, channel, NODE_ID);
        } catch (Exception e) {
            log.error("[Redis PubSub Dispatch Failed] Topic: {}, Error: {}", topic, e.getMessage());
        }
    }
}
