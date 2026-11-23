package com._P_Doodle.Backend.Config;

import com._P_Doodle.Backend.Security.WebSocketAuthChannelInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final WebSocketAuthChannelInterceptor webSocketAuthChannelInterceptor;
    private final String[] allowedOrigins;

    public WebSocketConfig(WebSocketAuthChannelInterceptor webSocketAuthChannelInterceptor,
                           @Value("${app.cors.allowed-origins}") String[] allowedOrigins) {
        this.webSocketAuthChannelInterceptor = webSocketAuthChannelInterceptor;
        this.allowedOrigins = allowedOrigins;
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        // /topic: room broadcasts; /queue: per-user messages (errors) via /user/queue/...
        config.enableSimpleBroker("/topic", "/queue");
        // Deliver broadcasts to each session in publish order. The outbound
        // channel is a thread pool too, so without this a client can receive a
        // stroke's MOVE batches out of order under load.
        config.setPreservePublishOrder(true);
        // Set prefix for messages from client to server
        config.setApplicationDestinationPrefixes("/app");
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(webSocketAuthChannelInterceptor);
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // Process each session's messages in the order they arrived. The inbound
        // channel is a thread pool, so without this a client's START/MOVE/END
        // frames can be handled out of order under load (found by
        // loadtest/draw-latency.js: END before START, scrambled stroke points).
        registry.setPreserveReceiveOrder(true);
        // Safe code + message in ERROR frames instead of raw exception text.
        registry.setErrorHandler(new StompErrorHandler());
        registry.addEndpoint("/ws")
                // Only the frontend's origins may open a browser websocket (same list as CORS).
                // Non-browser clients send no Origin header and are judged by their token alone.
                .setAllowedOriginPatterns(allowedOrigins)
                .withSockJS();
    }
}
