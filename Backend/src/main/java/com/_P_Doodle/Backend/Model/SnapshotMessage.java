package com._P_Doodle.Backend.Model;

/**
 * A point-in-time copy of a room's board, produced after END / UNDO / CLEAR.
 * Published to RabbitMQ when app.rabbitmq.enabled=true; otherwise written
 * directly by the in-process snapshot writer.
 */
public record SnapshotMessage(String roomCode, long version, String snapshotJson) {
}
