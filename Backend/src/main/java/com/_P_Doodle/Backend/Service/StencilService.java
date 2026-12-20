package com._P_Doodle.Backend.Service;

import com._P_Doodle.Backend.Api.ApiException;
import com._P_Doodle.Backend.Model.SavedStencil;
import com._P_Doodle.Backend.Model.StrokePoint;
import com._P_Doodle.Backend.Repository.SavedStencilRepository;
import com._P_Doodle.Backend.Repository.UserRepository;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A user's saved stencils. Every query is limited to the owner; somebody else's id answers 404,
 * the same as one that does not exist.
 */
@Service
public class StencilService {

    // What a board accepts of one stencil (MAX_STENCIL_* in the frontend's stencil.ts).
    static final int MAX_STROKES = 1500;
    static final int MAX_POINTS = 20_000;
    static final int MAX_SIDE = 10_000;
    static final int MAX_PREVIEW_LENGTH = 150_000;
    static final int MAX_MASK_LENGTH = 300_000;
    private static final Pattern PNG = Pattern.compile("data:image/png;base64,[A-Za-z0-9+/]++={0,2}");

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Line(List<StrokePoint> points, double thickness, double opacity) {}

    /** The lines as Sketch-Engine returned them, in pixels of a width x height image. */
    public record Sketch(double width, double height, List<Line> strokes) {}

    /** sketch is the stored JSON, sent as it is. */
    public record StencilDetail(@JsonRawValue String sketch, String mask) {}

    public record StencilItem(UUID id, String preview, long createdAt) {}  // createdAt: epoch millis

    public record StencilList(List<StencilItem> stencils, int max) {}

    private final SavedStencilRepository stencils;
    private final UserRepository users;
    private final ObjectMapper objectMapper;
    private final int maxSaved;

    public StencilService(SavedStencilRepository stencils, UserRepository users, ObjectMapper objectMapper,
                          @Value("${app.stencils.max-saved:30}") int maxSaved) {
        this.stencils = stencils;
        this.users = users;
        this.objectMapper = objectMapper;
        this.maxSaved = maxSaved;
    }

    @Transactional(readOnly = true)
    public StencilList list(String userId) {
        List<StencilItem> items = stencils.findItems(UUID.fromString(userId)).stream()
                .map(i -> new StencilItem(i.id(), i.preview(), i.createdAt().toEpochMilli()))
                .toList();
        return new StencilList(items, maxSaved);
    }

    @Transactional(readOnly = true)
    public StencilDetail get(String userId, UUID id) {
        return stencils.findByIdAndUserId(id, UUID.fromString(userId))
                .map(s -> new StencilDetail(s.getSketchJson(), s.getMask()))
                .orElseThrow(StencilService::notFound);
    }

    @Transactional
    public StencilItem save(String userId, Sketch sketch, String mask, String preview) {
        validate(sketch, mask, preview);
        UUID user = UUID.fromString(userId);
        // Locked until the end of the transaction, so two parallel saves cannot both pass the limit.
        users.findByIdForUpdate(userId)
                .orElseThrow(() -> ApiException.notFound("USER_NOT_FOUND", "Your account was not found. Please sign in again."));
        if (stencils.countByUserId(user) >= maxSaved) {
            throw ApiException.conflict("STENCIL_LIMIT", "This stencil was not saved: you already have " + maxSaved
                    + ". Delete one to save new ones.");
        }
        SavedStencil saved = stencils.save(new SavedStencil(user, toJson(sketch), mask, preview, Instant.now()));
        return new StencilItem(saved.getId(), preview, saved.getCreatedAt().toEpochMilli());
    }

    @Transactional
    public void delete(String userId, UUID id) {
        if (stencils.deleteOwned(id, UUID.fromString(userId)) == 0) throw notFound();
    }

    private static void validate(Sketch sketch, String mask, String preview) {
        boolean ok = isPng(preview, MAX_PREVIEW_LENGTH) && isPng(mask, MAX_MASK_LENGTH)
                && sketch.width() >= 1 && sketch.width() <= MAX_SIDE
                && sketch.height() >= 1 && sketch.height() <= MAX_SIDE
                && sketch.strokes() != null && !sketch.strokes().isEmpty() && sketch.strokes().size() <= MAX_STROKES
                && sketch.strokes().stream().allMatch(StencilService::isValid)
                && sketch.strokes().stream().mapToInt(l -> l.points().size()).sum() <= MAX_POINTS;
        if (!ok) throw ApiException.badRequest("INVALID_STENCIL", "This stencil can't be saved.");
    }

    private static boolean isPng(String dataUrl, int maxLength) {
        return dataUrl != null && dataUrl.length() <= maxLength && PNG.matcher(dataUrl).matches();
    }

    private static boolean isValid(Line line) {
        return line != null && line.points() != null && !line.points().isEmpty()
                && line.thickness() >= 0 && line.thickness() <= MAX_SIDE
                && line.opacity() >= 0 && line.opacity() <= 1
                // Written so that NaN fails too.
                && line.points().stream().allMatch(p -> p != null && Math.abs(p.getX()) <= 2 * MAX_SIDE && Math.abs(p.getY()) <= 2 * MAX_SIDE);
    }

    private String toJson(Sketch sketch) {
        try {
            return objectMapper.writeValueAsString(sketch);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize a stencil", e);
        }
    }

    private static ApiException notFound() {
        return ApiException.notFound("STENCIL_NOT_FOUND", "This stencil no longer exists.");
    }
}
