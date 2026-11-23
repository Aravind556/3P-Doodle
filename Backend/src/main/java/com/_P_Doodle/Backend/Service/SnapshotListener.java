package com._P_Doodle.Backend.Service;

import com._P_Doodle.Backend.Config.RabbitConfig;
import com._P_Doodle.Backend.Model.SnapshotMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Consumes snapshot messages and writes them to PostgreSQL. Every instance
 * consumes from the same queue, so any instance may save any room's snapshot;
 * saveSnapshotIfNewer is atomic, so redelivery and out-of-order consumption are
 * harmless. A thrown exception triggers the configured retry; after the final
 * attempt the message is dead-lettered (default-requeue-rejected=false).
 */
@Component
@ConditionalOnProperty(prefix = "app.rabbitmq", name = "enabled", havingValue = "true")
public class SnapshotListener {

    private final WhiteboardStateService whiteboardStateService;
    private final ObjectMapper objectMapper;

    public SnapshotListener(WhiteboardStateService whiteboardStateService, ObjectMapper objectMapper) {
        this.whiteboardStateService = whiteboardStateService;
        this.objectMapper = objectMapper;
    }

    @RabbitListener(queues = RabbitConfig.QUEUE)
    public void onMessage(String body) throws Exception {
        SnapshotMessage message = objectMapper.readValue(body, SnapshotMessage.class);
        whiteboardStateService.saveSnapshotIfNewer(message);
    }
}
