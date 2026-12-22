package com.believeus.location.websocket;

import jakarta.websocket.server.ServerContainer;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

    private static final int MAX_MESSAGE_BUFFER_BYTES = 64 * 1024;
    private static final long MAX_SESSION_IDLE_TIMEOUT_MS = 120_000L;
    private static final long ASYNC_SEND_TIMEOUT_MS = 5_000L;

    private final SyncWebSocketHandler syncWebSocketHandler;
    private final JwtWebSocketHandshakeInterceptor jwtWebSocketHandshakeInterceptor;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(syncWebSocketHandler, "/ws", "/ws/**")
                .addInterceptors(jwtWebSocketHandshakeInterceptor)
                .setAllowedOriginPatterns("*");
    }

    /**
     * Configures WebSocket buffer sizes and timeouts on real Servlet containers
     * without failing MockMvc/@SpringBootTest contexts where ServerContainer is absent.
     */
    @Bean
    public ServletContextInitializer webSocketContainerInitializer() {
        return servletContext -> {
            Object containerAttr = servletContext.getAttribute(ServerContainer.class.getName());
            if (containerAttr instanceof ServerContainer) {
                ServletServerContainerFactoryBean factoryBean = new ServletServerContainerFactoryBean();
                factoryBean.setServletContext(servletContext);
                factoryBean.setMaxTextMessageBufferSize(MAX_MESSAGE_BUFFER_BYTES);
                factoryBean.setMaxBinaryMessageBufferSize(MAX_MESSAGE_BUFFER_BYTES);
                factoryBean.setMaxSessionIdleTimeout(MAX_SESSION_IDLE_TIMEOUT_MS);
                factoryBean.setAsyncSendTimeout(ASYNC_SEND_TIMEOUT_MS);
                factoryBean.afterPropertiesSet();
            }
        };
    }
}
