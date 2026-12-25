package com.believeus.location.websocket;

import com.believeus.location.entity.UserEntity;
import com.believeus.location.repository.UserRepository;
import com.believeus.location.service.JwtTokenService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class JwtWebSocketHandshakeInterceptor implements HandshakeInterceptor {

    public static final String ATTR_AUTHENTICATED = "wsAuthenticated";
    public static final String ATTR_USER_ID = "wsUserId";
    public static final String ATTR_COUPLE_SPACE_ID = "wsCoupleSpaceId";
    public static final String ATTR_EMAIL = "wsEmail";
    public static final String ATTR_ROLE = "wsRole";

    private final JwtTokenService jwtTokenService;
    private final UserRepository userRepository;

    @Override
    public boolean beforeHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Map<String, Object> attributes) {

        String token = extractToken(request);
        if (token == null || token.isBlank()) {
            log.warn("[WS Auth] Rejected WebSocket handshake: missing JWT token");
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        Map<String, Object> claims = jwtTokenService.extractAllClaims(token);
        if (claims == null) {
            log.warn("[WS Auth] Rejected WebSocket handshake: invalid or expired JWT token");
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        String userId = (String) claims.get("sub");
        if (userId == null || userId.isBlank()) {
            log.warn("[WS Auth] Rejected WebSocket handshake: JWT missing subject");
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        String coupleSpaceId = (String) claims.get("coupleSpaceId");
        String email = (String) claims.get("email");
        String role = (String) claims.get("role");

        // Fallback: if token was minted before pairing, load current coupleSpaceId from DB
        if (coupleSpaceId == null || coupleSpaceId.isBlank()) {
            try {
                UserEntity user = userRepository.findById(userId).orElse(null);
                if (user != null) {
                    if (user.getCoupleSpaceId() != null && !user.getCoupleSpaceId().isBlank()) {
                        coupleSpaceId = user.getCoupleSpaceId();
                    }
                    if (role == null || role.isBlank()) {
                        role = user.getRole();
                    }
                }
            } catch (Exception e) {
                log.warn("[WS Auth] Failed DB lookup for user '{}' coupleSpaceId: {}", userId, e.getMessage());
            }
        }

        attributes.put(ATTR_AUTHENTICATED, true);
        attributes.put(ATTR_USER_ID, userId);
        if (coupleSpaceId != null && !coupleSpaceId.isBlank()) {
            attributes.put(ATTR_COUPLE_SPACE_ID, coupleSpaceId);
        }
        if (email != null) {
            attributes.put(ATTR_EMAIL, email);
        }
        if (role != null) {
            attributes.put(ATTR_ROLE, role);
        }

        return true;
    }

    @Override
    public void afterHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Exception exception) {
        // No-op
    }

    private String extractToken(ServerHttpRequest request) {
        String authHeader = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return authHeader.substring(7).trim();
        }
        return UriComponentsBuilder.fromUri(request.getURI())
                .build()
                .getQueryParams()
                .getFirst("token");
    }
}
