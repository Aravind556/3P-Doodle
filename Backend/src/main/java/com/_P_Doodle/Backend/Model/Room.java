package com._P_Doodle.Backend.Model;

import jakarta.persistence.*;
import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "rooms")
public class Room {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @Column(unique = true, nullable = false, length = 6)
    private String roomCode;

    @Column(nullable = false)
    private UUID user1Id;

    @Column
    private UUID user2Id;

    @Column(nullable = false)
    private Boolean isLocked = false;

    @Column(nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    // A member who deletes the room from their list is marked removed; the room (and its board)
    // is only deleted once every member has removed it. "default false" lets Hibernate add the
    // columns to an existing table without failing on existing rows.
    @Column(nullable = false, columnDefinition = "boolean default false")
    private Boolean user1Removed = false;

    @Column(nullable = false, columnDefinition = "boolean default false")
    private Boolean user2Removed = false;

    /** True if userId is a member who has not removed the room from their list. */
    public boolean isActiveMember(UUID userId) {
        return (userId.equals(user1Id) && !Boolean.TRUE.equals(user1Removed))
                || (userId.equals(user2Id) && !Boolean.TRUE.equals(user2Removed));
    }

    /** True if userId was ever a member, including one who removed the room. */
    public boolean isMember(UUID userId) {
        return userId.equals(user1Id) || userId.equals(user2Id);
    }

    public UUID partnerOf(UUID userId) {
        return userId.equals(user1Id) ? user2Id : user1Id;
    }

    public boolean partnerRemoved(UUID userId) {
        return userId.equals(user1Id) ? Boolean.TRUE.equals(user2Removed) : Boolean.TRUE.equals(user1Removed);
    }

    public void setRemoved(UUID userId, boolean removed) {
        if (userId.equals(user1Id)) user1Removed = removed;
        if (userId.equals(user2Id)) user2Removed = removed;
    }

    /** Members who still have the room in their list. */
    public int activeMemberCount() {
        int n = 0;
        if (user1Id != null && !Boolean.TRUE.equals(user1Removed)) n++;
        if (user2Id != null && !Boolean.TRUE.equals(user2Removed)) n++;
        return n;
    }

    // Getters and Setters
    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public String getRoomCode() {
        return roomCode;
    }

    public void setRoomCode(String roomCode) {
        this.roomCode = roomCode;
    }

    public UUID getUser1Id() {
        return user1Id;
    }

    public void setUser1Id(UUID user1Id) {
        this.user1Id = user1Id;
    }

    public UUID getUser2Id() {
        return user2Id;
    }

    public void setUser2Id(UUID user2Id) {
        this.user2Id = user2Id;
    }

    public Boolean getIsLocked() {
        return isLocked;
    }

    public void setIsLocked(Boolean isLocked) {
        this.isLocked = isLocked;
    }

    public Boolean getUser1Removed() { return user1Removed; }
    public void setUser1Removed(Boolean user1Removed) { this.user1Removed = user1Removed; }
    public Boolean getUser2Removed() { return user2Removed; }
    public void setUser2Removed(Boolean user2Removed) { this.user2Removed = user2Removed; }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
