package com._P_Doodle.Backend.Repository;

import com._P_Doodle.Backend.Model.Room;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface RoomRepository extends JpaRepository<Room, UUID> {

    Optional<Room> findByRoomCode(String roomCode);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Room r WHERE r.roomCode = :roomCode")
    Optional<Room> findByRoomCodeForUpdate(@Param("roomCode") String roomCode);

    /** Rooms in the user's saved list (member and not removed), newest first. */
    @Query("SELECT r FROM Room r WHERE (r.user1Id = :userId AND r.user1Removed = false) "
            + "OR (r.user2Id = :userId AND r.user2Removed = false) ORDER BY r.createdAt DESC")
    List<Room> findSavedRooms(@Param("userId") UUID userId);

    @Query("SELECT COUNT(r) FROM Room r WHERE (r.user1Id = :userId AND r.user1Removed = false) "
            + "OR (r.user2Id = :userId AND r.user2Removed = false)")
    long countSavedRooms(@Param("userId") UUID userId);

    boolean existsByRoomCode(String roomCode);
}
