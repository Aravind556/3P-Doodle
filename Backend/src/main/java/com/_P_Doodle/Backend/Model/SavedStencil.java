package com._P_Doodle.Backend.Model;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.UUID;

/** A line drawing a user made from a photo and can place on any of their boards. Private to its owner. */
@Entity
@Table(name = "saved_stencils", indexes = @Index(name = "idx_saved_stencils_user", columnList = "userId, createdAt"))
public class SavedStencil {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @Column(nullable = false)
    private UUID userId;

    // Plain TEXT, not @Lob: see WhiteboardSnapshot.
    @Column(nullable = false, columnDefinition = "TEXT")
    private String sketchJson;

    /** Small PNG data URL, so the list can be shown without loading any lines. */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String preview;

    /** PNG data URL, same shape as the sketch: white = the subject, black = the rest. Null if saved before masks were kept. */
    @Column(columnDefinition = "TEXT")
    private String mask;

    @Column(nullable = false)
    private Instant createdAt;

    public SavedStencil() {}

    public SavedStencil(UUID userId, String sketchJson, String mask, String preview, Instant createdAt) {
        this.userId = userId;
        this.sketchJson = sketchJson;
        this.mask = mask;
        this.preview = preview;
        this.createdAt = createdAt;
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public UUID getUserId() { return userId; }
    public String getSketchJson() { return sketchJson; }
    public String getMask() { return mask; }
    public String getPreview() { return preview; }
    public Instant getCreatedAt() { return createdAt; }
}
