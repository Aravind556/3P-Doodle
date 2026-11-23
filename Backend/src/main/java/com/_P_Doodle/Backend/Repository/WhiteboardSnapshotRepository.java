package com._P_Doodle.Backend.Repository;

import com._P_Doodle.Backend.Model.WhiteboardSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

public interface WhiteboardSnapshotRepository extends JpaRepository<WhiteboardSnapshot, UUID> {
    Optional<WhiteboardSnapshot> findByRoomCode(String roomCode);

    boolean existsByRoomCode(String roomCode);

    @Modifying
    @Transactional
    @Query("DELETE FROM WhiteboardSnapshot s WHERE s.roomCode = :roomCode")
    int deleteByRoomCode(@Param("roomCode") String roomCode);

    // Atomic "write only if newer": with several RabbitMQ consumers (one per
    // instance) two snapshots of the same room can be saved concurrently, and a
    // read-then-save version check would let the older one win.
    @Modifying
    @Transactional
    @Query("UPDATE WhiteboardSnapshot s SET s.snapshotJson = :json, s.version = :version, s.updatedAt = :updatedAt "
            + "WHERE s.roomCode = :roomCode AND s.version < :version")
    int updateIfNewer(@Param("roomCode") String roomCode,
                      @Param("version") long version,
                      @Param("json") String json,
                      @Param("updatedAt") LocalDateTime updatedAt);
}
