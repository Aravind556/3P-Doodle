package com._P_Doodle.Backend.Service;

import com._P_Doodle.Backend.Model.DrawEvent;
import com._P_Doodle.Backend.Model.DrawEventType;
import com._P_Doodle.Backend.Model.SnapshotMessage;
import com._P_Doodle.Backend.Model.StrokePoint;
import com._P_Doodle.Backend.Model.StrokeSnapshot;
import com._P_Doodle.Backend.Model.WhiteboardSnapshot;
import com._P_Doodle.Backend.Model.WhiteboardStateResponse;
import com._P_Doodle.Backend.Api.ApiException;
import com._P_Doodle.Backend.Repository.RoomRepository;
import com._P_Doodle.Backend.Repository.WhiteboardSnapshotRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.amqp.AmqpException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

@Service
public class WhiteboardStateService {

    private static final Logger log = LoggerFactory.getLogger(WhiteboardStateService.class);
    private static final int PERSIST_THREADS = 2;

    // Input limits: the room's board lives in memory, so bound what one client can make it hold.
    static final int MAX_ROOM_CODE_LENGTH = 16;
    static final int MAX_STROKE_ID_LENGTH = 64;
    static final int MAX_COLOR_LENGTH = 32;
    static final int MAX_TOOL_LENGTH = 16;
    static final int MAX_THICKNESS = 1000;
    static final int MAX_POINTS_PER_EVENT = 1000;
    static final int MAX_POINTS_PER_STROKE = 50_000;
    static final int MAX_STROKES_PER_BATCH = 100;
    private static final Pattern STENCIL_ID = Pattern.compile("[A-Za-z0-9-]{1,40}");

    // While a stencil is arriving in batches nothing is saved; the board is saved once, after its
    // last batch. If that batch never comes, saving resumes this long after the latest one.
    static final long STENCIL_SAVE_HOLD_MILLIS = 10_000;

    private final RoomMembershipCache membershipCache;
    private final RoomRepository roomRepository;
    private final WhiteboardSnapshotRepository snapshotRepository;
    private final ObjectMapper objectMapper;
    private final Executor persistExecutor;
    private final ExecutorService ownedExecutor;

    // Visible for tests.
    LongSupplier clockMillis = () -> System.nanoTime() / 1_000_000;

    private final Map<String, RoomWhiteboardState> roomStates = new ConcurrentHashMap<>();

    // Latest not-yet-written snapshot per room. While an entry exists for a room,
    // exactly one writer task owns that room, so writes are never reordered and a
    // burst of END events collapses into a single save of the newest state.
    private final Map<String, PendingSnapshot> pendingSnapshots = new ConcurrentHashMap<>();

    // Present only when app.rabbitmq.enabled=true: the writer then publishes to
    // RabbitMQ and SnapshotListener does the DB write. When absent, the writer
    // saves to PostgreSQL directly. Either way the room lock is never held.
    private SnapshotPublisher snapshotPublisher;

    @Autowired(required = false)
    public void setSnapshotPublisher(SnapshotPublisher snapshotPublisher) {
        this.snapshotPublisher = snapshotPublisher;
    }

    @Autowired
    public WhiteboardStateService(
            RoomMembershipCache membershipCache,
            RoomRepository roomRepository,
            WhiteboardSnapshotRepository snapshotRepository,
            ObjectMapper objectMapper) {
        this(membershipCache, roomRepository, snapshotRepository, objectMapper, newPersistExecutor());
    }

    // Visible for tests: pass Runnable::run to persist synchronously.
    WhiteboardStateService(
            RoomMembershipCache membershipCache,
            RoomRepository roomRepository,
            WhiteboardSnapshotRepository snapshotRepository,
            ObjectMapper objectMapper,
            Executor persistExecutor) {
        this.membershipCache = membershipCache;
        this.roomRepository = roomRepository;
        this.snapshotRepository = snapshotRepository;
        this.objectMapper = objectMapper;
        this.persistExecutor = persistExecutor;
        this.ownedExecutor = persistExecutor instanceof ExecutorService es ? es : null;
    }

    private static ExecutorService newPersistExecutor() {
        AtomicInteger n = new AtomicInteger();
        return Executors.newFixedThreadPool(PERSIST_THREADS, r -> {
            Thread t = new Thread(r, "snapshot-writer-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    // Flush queued snapshots on shutdown (e.g. blue/green switch) so the last
    // strokes are not lost. Runs before the DataSource is closed because this
    // bean depends on the repository.
    @PreDestroy
    void shutdown() throws InterruptedException {
        if (ownedExecutor == null) {
            return;
        }
        ownedExecutor.shutdown();
        if (!ownedExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
            log.warn("Timed out flushing {} pending whiteboard snapshots on shutdown", pendingSnapshots.size());
        }
    }

    public boolean userBelongsToRoom(String roomCode, String userId) {
        return membershipCache.isMember(roomCode, userId);
    }

    public WhiteboardStateResponse getState(String roomCode, String userId) {
        if (!userBelongsToRoom(roomCode, userId)) {
            throw ApiException.notFound("ROOM_NOT_FOUND", "This room doesn't exist or you are no longer a member.");
        }

        while (true) {
            RoomWhiteboardState state = getOrLoadState(roomCode);
            synchronized (state) {
                if (state.closed) continue; // closed between lookup and lock: reload it
                return new WhiteboardStateResponse(roomCode, state.version.get(), copyStrokes(state.committedStrokes));
            }
        }
    }

    public boolean isLoaded(String roomCode) {
        return roomStates.containsKey(roomCode);
    }

    /**
     * Saves the room's current board to the database, then frees its memory. Called when nobody
     * is connected to the room any more. Returns false (and keeps the board in memory) if the
     * save fails, so nothing is lost; the caller retries later. A room with no changes since it
     * was loaded is freed without a write.
     */
    public boolean closeRoom(String roomCode) {
        RoomWhiteboardState state = roomStates.get(roomCode);
        if (state == null) {
            return true;
        }
        long version;
        synchronized (state) {
            if (state.closed) {
                return true;
            }
            version = state.version.get();
            if (version > state.loadedVersion) {
                try {
                    List<StrokeSnapshot> all = new ArrayList<>(copyStrokes(state.committedStrokes));
                    all.addAll(copyStrokes(new ArrayList<>(state.activeStrokes.values())));
                    // Written directly (not via RabbitMQ): memory is freed only once the board is in the DB.
                    saveSnapshotIfNewer(new SnapshotMessage(roomCode, version, objectMapper.writeValueAsString(all)));
                } catch (Exception e) {
                    log.warn("Could not save room {} on close (keeping it in memory, will retry): {}", roomCode, e.toString());
                    return false;
                }
            }
            // Any request still holding this object sees closed=true and reloads from the DB.
            state.closed = true;
            roomStates.remove(roomCode, state);
        }
        log.info("Room {} closed: snapshot saved (version {}), memory freed", roomCode, version);
        return true;
    }

    /** Drops the room's board without saving (the room was deleted). */
    public void discardRoom(String roomCode) {
        pendingSnapshots.remove(roomCode);
        RoomWhiteboardState state = roomStates.remove(roomCode);
        if (state != null) {
            synchronized (state) {
                state.closed = true;
            }
        }
    }

    // Intentionally not @Transactional at this level: START/MOVE events never touch
    // the database, so wrapping every draw message in a Spring-managed transaction
    // would needlessly acquire a connection from a small pool for pure in-memory work.
    // The DB writes inside persistState() are already individually transactional via
    // Spring Data JPA's repository proxies (findByRoomCode / save), and concurrent
    // access to a room's state is already serialized by the synchronized block below.
    public DrawEvent applyEvent(DrawEvent event) {
        validateEvent(event);

        while (true) {
        RoomWhiteboardState state = getOrLoadState(event.getRoomCode());
        synchronized (state) {
            if (state.closed) continue; // the room was closed between lookup and lock: reload it
            DrawEventType type = DrawEventType.valueOf(event.getEventType().toUpperCase());
            switch (type) {
                case START -> applyStart(state, event);
                case MOVE  -> applyMove(state, event);
                case END   -> applyEnd(state, event);
                case CLEAR -> applyClear(state);
                case UNDO  -> applyUndo(state, event);
                case STROKES -> applyStrokes(state, event);
                default    -> throw new IllegalArgumentException("Unsupported event type: " + event.getEventType());
            }

            long version = state.version.incrementAndGet();
            event.setVersion(version);

            // END/CLEAR/UNDO change the durable board, so snapshot it. Only the
            // in-memory copy happens under the room lock; JSON serialization and
            // the publish (RabbitMQ) or DB write run on a background writer, so a
            // slow broker/database never stalls other draw events in the room. A
            // failure is logged by the writer and never blocks the live broadcast.
            // Batches of a stencil (and anything else drawn meanwhile) wait for its last batch.
            boolean durable = type == DrawEventType.END || type == DrawEventType.CLEAR
                    || type == DrawEventType.UNDO || type == DrawEventType.STROKES;
            if (durable && !state.isStencilArriving(clockMillis.getAsLong())) {
                // Committed strokes are never modified, so sharing them is safe and only the list is
                // copied; active strokes are still growing and need a deep copy.
                List<StrokeSnapshot> allStrokes = new ArrayList<>(state.committedStrokes);
                allStrokes.addAll(copyStrokes(new ArrayList<>(state.activeStrokes.values())));
                schedulePersist(event.getRoomCode(), new PendingSnapshot(allStrokes, version));
            }

            return event;
        }
        }
    }

    private void schedulePersist(String roomCode, PendingSnapshot snapshot) {
        PendingSnapshot previous = pendingSnapshots.put(roomCode, snapshot);
        if (previous != null) {
            // A writer already owns this room and will pick up the newer snapshot.
            return;
        }
        try {
            persistExecutor.execute(() -> drainRoom(roomCode));
        } catch (RejectedExecutionException e) {
            pendingSnapshots.remove(roomCode, snapshot);
            log.error("Snapshot writer rejected room {} (shutting down?)", roomCode, e);
        }
    }

    private void drainRoom(String roomCode) {
        while (true) {
            PendingSnapshot snapshot = pendingSnapshots.get(roomCode);
            if (snapshot == null) {
                return;
            }
            try {
                persistState(roomCode, snapshot);
            } catch (Exception e) {
                log.error("Failed to {} whiteboard snapshot for room {} (live state unaffected)",
                        snapshotPublisher != null ? "publish" : "persist", roomCode, e);
            }
            // Release ownership only if nothing newer arrived during the save.
            if (pendingSnapshots.remove(roomCode, snapshot)) {
                return;
            }
        }
    }

    private void validateEvent(DrawEvent event) {
        if (event.getRoomCode() == null || event.getRoomCode().isBlank()) {
            throw new IllegalArgumentException("roomCode is required");
        }
        if (event.getRoomCode().length() > MAX_ROOM_CODE_LENGTH
                || (event.getStrokeId() != null && event.getStrokeId().length() > MAX_STROKE_ID_LENGTH)
                || (event.getColor() != null && event.getColor().length() > MAX_COLOR_LENGTH)
                || (event.getTool() != null && event.getTool().length() > MAX_TOOL_LENGTH)
                || (event.getThickness() != null && (event.getThickness() < 0 || event.getThickness() > MAX_THICKNESS))
                || (event.getPoints() != null && event.getPoints().size() > MAX_POINTS_PER_EVENT)) {
            throw new IllegalArgumentException("event field too large or out of range");
        }
        if (event.getUserId() == null || event.getUserId().isBlank()) {
            throw new IllegalArgumentException("userId is required");
        }
        if (event.getEventType() == null || event.getEventType().isBlank()) {
            throw new IllegalArgumentException("eventType is required");
        }
        try {
            DrawEventType.valueOf(event.getEventType().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unsupported event type: " + event.getEventType());
        }
        if (event.getStencilId() != null && !STENCIL_ID.matcher(event.getStencilId()).matches()) {
            throw new IllegalArgumentException("stencilId is invalid");
        }
        if (DrawEventType.STROKES.name().equalsIgnoreCase(event.getEventType())) {
            validateStrokeBatch(event);
        }
        if (!userBelongsToRoom(event.getRoomCode(), event.getUserId())) {
            throw new IllegalArgumentException("User is not part of this room");
        }
    }

    private void validateStrokeBatch(DrawEvent event) {
        List<StrokeSnapshot> strokes = event.getStrokes();
        if (event.getStencilId() == null) {
            throw new IllegalArgumentException("stencilId is required");
        }
        if (strokes == null || strokes.isEmpty() || strokes.size() > MAX_STROKES_PER_BATCH) {
            throw new IllegalArgumentException("a batch needs 1 to " + MAX_STROKES_PER_BATCH + " strokes");
        }
        int points = 0;
        for (StrokeSnapshot s : strokes) {
            if (s == null || s.getStrokeId() == null || s.getStrokeId().length() > MAX_STROKE_ID_LENGTH
                    || !s.getStrokeId().startsWith(event.getStencilId() + ":")
                    || s.getColor() == null || s.getColor().isBlank() || s.getColor().length() > MAX_COLOR_LENGTH
                    || s.getTool() == null || s.getTool().isBlank() || s.getTool().length() > MAX_TOOL_LENGTH
                    || s.getThickness() == null || s.getThickness() < 1 || s.getThickness() > MAX_THICKNESS
                    || s.getPoints() == null || s.getPoints().isEmpty() || s.getPoints().contains(null)) {
                throw new IllegalArgumentException("invalid stroke in batch");
            }
            points += s.getPoints().size();
        }
        if (points > MAX_POINTS_PER_EVENT) {
            throw new IllegalArgumentException("too many points in batch");
        }
    }

    /**
     * Adds a batch of finished strokes. A stroke that is already on the board is left where it is, so
     * a client can safely resend a batch whose acknowledgement (the broadcast) it did not see.
     */
    private void applyStrokes(RoomWhiteboardState state, DrawEvent event) {
        Set<String> present = new HashSet<>();
        for (StrokeSnapshot s : state.committedStrokes) {
            present.add(s.getStrokeId());
        }
        for (StrokeSnapshot s : event.getStrokes()) {
            s.setUserId(event.getUserId());
            if (present.add(s.getStrokeId())) {
                state.committedStrokes.add(cloneStroke(s));
            }
        }
        if (Boolean.TRUE.equals(event.getLast())) {
            state.arrivingStencils.remove(event.getStencilId());
        } else {
            state.arrivingStencils.put(event.getStencilId(), clockMillis.getAsLong() + STENCIL_SAVE_HOLD_MILLIS);
        }
    }

    private void applyStart(RoomWhiteboardState state, DrawEvent event) {
        requireStrokePayload(event);
        StrokeSnapshot stroke = new StrokeSnapshot();
        stroke.setStrokeId(event.getStrokeId());
        stroke.setUserId(event.getUserId());
        stroke.setColor(event.getColor());
        stroke.setThickness(event.getThickness());
        stroke.setTool(event.getTool());
        stroke.setPoints(new ArrayList<>());
        // START carries x/y; a stroke can also be opened by an END that carries only
        // a points batch (if its START was lost), so take whichever is present.
        appendPoints(stroke, event);
        state.activeStrokes.put(event.getStrokeId(), stroke);
    }

    private void applyMove(RoomWhiteboardState state, DrawEvent event) {
        requireStrokePayload(event);
        StrokeSnapshot stroke = state.activeStrokes.get(event.getStrokeId());
        if (stroke == null) {
            stroke = new StrokeSnapshot();
            stroke.setStrokeId(event.getStrokeId());
            stroke.setUserId(event.getUserId());
            stroke.setColor(event.getColor());
            stroke.setThickness(event.getThickness());
            stroke.setTool(event.getTool());
            stroke.setPoints(new ArrayList<>());
            state.activeStrokes.put(event.getStrokeId(), stroke);
        }
        appendPoints(stroke, event);
    }

    private void applyEnd(RoomWhiteboardState state, DrawEvent event) {
        requireStrokePayload(event);
        StrokeSnapshot stroke = state.activeStrokes.get(event.getStrokeId());
        if (stroke == null) {
            applyStart(state, event); // already appends this event's points
            stroke = state.activeStrokes.get(event.getStrokeId());
        } else {
            appendPoints(stroke, event);
        }
        state.activeStrokes.remove(event.getStrokeId());
        state.committedStrokes.removeIf(s -> s.getStrokeId().equals(event.getStrokeId()));
        state.committedStrokes.add(cloneStroke(stroke));
    }

    private void applyClear(RoomWhiteboardState state) {
        state.activeStrokes.clear();
        state.committedStrokes.clear();
        state.arrivingStencils.clear();
    }

    private void applyUndo(RoomWhiteboardState state, DrawEvent event) {
        String userId = event.getUserId();
        String strokeId = event.getStrokeId();
        if (event.getStencilId() != null) {
            String prefix = event.getStencilId() + ":";
            state.committedStrokes.removeIf(s -> s.getStrokeId().startsWith(prefix) && userId.equals(s.getUserId()));
            state.arrivingStencils.remove(event.getStencilId());
            return;
        }
        if (strokeId != null && !strokeId.isBlank()) {
            state.committedStrokes.removeIf(s -> strokeId.equals(s.getStrokeId()) && userId.equals(s.getUserId()));
            state.activeStrokes.remove(strokeId);
            return;
        }

        for (int i = state.committedStrokes.size() - 1; i >= 0; i--) {
            if (userId.equals(state.committedStrokes.get(i).getUserId())) {
                state.committedStrokes.remove(i);
                return;
            }
        }
    }

    private void requireStrokePayload(DrawEvent event) {
        if (event.getStrokeId() == null || event.getStrokeId().isBlank()) {
            throw new IllegalArgumentException("strokeId is required");
        }
        boolean hasSinglePoint = event.getX() != null && event.getY() != null;
        boolean hasBatchPoints = event.getPoints() != null && !event.getPoints().isEmpty();
        if (!hasSinglePoint && !hasBatchPoints) {
            throw new IllegalArgumentException("point payload is required");
        }
        if (event.getColor() == null || event.getColor().isBlank()) {
            throw new IllegalArgumentException("color is required");
        }
        if (event.getThickness() == null) {
            throw new IllegalArgumentException("thickness is required");
        }
        if (event.getTool() == null || event.getTool().isBlank()) {
            throw new IllegalArgumentException("tool is required");
        }
    }

    private RoomWhiteboardState getOrLoadState(String roomCode) {
        return roomStates.computeIfAbsent(roomCode, this::loadRoomState);
    }

    // A database failure here propagates (and nothing is cached), so the caller gets a
    // "try again" error instead of an empty board whose new strokes could never be saved over
    // the real one. Only an unreadable snapshot (corrupt JSON) falls back to an empty board.
    private RoomWhiteboardState loadRoomState(String roomCode) {
        RoomWhiteboardState state = new RoomWhiteboardState();
        snapshotRepository.findByRoomCode(roomCode).ifPresent(snapshot -> {
            long savedVersion = snapshot.getVersion() == null ? 0L : snapshot.getVersion();
            try {
                List<StrokeSnapshot> strokes = objectMapper.readValue(snapshot.getSnapshotJson(), new TypeReference<List<StrokeSnapshot>>() {});
                state.committedStrokes.addAll(copyStrokes(strokes));
                log.debug("Loaded {} saved strokes for room {} from DB (version={})", strokes.size(), roomCode, savedVersion);
            } catch (Exception e) {
                log.error("Failed to parse whiteboard snapshot JSON for room {} - starting with an empty board", roomCode, e);
            }
            // Continue from the saved version either way, so later saves are "newer" than it.
            state.version.set(savedVersion);
        });
        state.loadedVersion = state.version.get();
        return state;
    }

    private void persistState(String roomCode, PendingSnapshot pending) throws Exception {
        SnapshotMessage message = new SnapshotMessage(roomCode, pending.version(),
                objectMapper.writeValueAsString(pending.strokes()));
        if (snapshotPublisher != null) {
            try {
                snapshotPublisher.publish(message);
                return;
            } catch (AmqpException e) {
                // Broker down or unreachable: don't lose the board, write it directly.
                log.warn("RabbitMQ publish failed for room {}, saving snapshot directly: {}", roomCode, e.getMessage());
            }
        }
        saveSnapshotIfNewer(message);
    }

    /**
     * Writes a snapshot unless the database already holds an equal or newer
     * version. Atomic (conditional UPDATE), so concurrent consumers on several
     * instances, redelivery and out-of-order messages can never roll a board back.
     */
    public void saveSnapshotIfNewer(SnapshotMessage message) {
        LocalDateTime now = LocalDateTime.now();
        if (snapshotRepository.updateIfNewer(message.roomCode(), message.version(), message.snapshotJson(), now) > 0) {
            log.debug("Persisted snapshot for room {} (version={})", message.roomCode(), message.version());
            return;
        }
        if (snapshotRepository.existsByRoomCode(message.roomCode())) {
            log.debug("Skipping stale snapshot for room {} (version={})", message.roomCode(), message.version());
            return;
        }
        if (!roomRepository.existsByRoomCode(message.roomCode())) {
            // The room was deleted while this snapshot was queued; don't recreate its board.
            log.debug("Skipping snapshot for deleted room {}", message.roomCode());
            return;
        }
        WhiteboardSnapshot snapshot = new WhiteboardSnapshot();
        snapshot.setRoomCode(message.roomCode());
        snapshot.setVersion(message.version());
        snapshot.setSnapshotJson(message.snapshotJson());
        snapshot.setUpdatedAt(now);
        try {
            snapshotRepository.save(snapshot);
        } catch (DataIntegrityViolationException e) {
            // Another consumer inserted the first row concurrently (room_code is unique).
            snapshotRepository.updateIfNewer(message.roomCode(), message.version(), message.snapshotJson(), now);
        }
        log.debug("Persisted first snapshot for room {} (version={})", message.roomCode(), message.version());
    }

    private record PendingSnapshot(List<StrokeSnapshot> strokes, long version) {}

    private List<StrokeSnapshot> copyStrokes(List<StrokeSnapshot> strokes) {
        return strokes.stream()
                .map(this::cloneStroke)
                .toList();
    }

    private StrokeSnapshot cloneStroke(StrokeSnapshot stroke) {
        StrokeSnapshot clone = new StrokeSnapshot();
        clone.setStrokeId(stroke.getStrokeId());
        clone.setUserId(stroke.getUserId());
        clone.setColor(stroke.getColor());
        clone.setThickness(stroke.getThickness());
        clone.setTool(stroke.getTool());
        List<StrokePoint> points = new ArrayList<>();
        if (stroke.getPoints() != null) {
            for (StrokePoint point : stroke.getPoints()) {
                points.add(new StrokePoint(point.getX(), point.getY()));
            }
        }
        clone.setPoints(points);
        return clone;
    }

    private void appendPoints(StrokeSnapshot stroke, DrawEvent event) {
        List<StrokePoint> points = stroke.getPoints();
        if (points == null) {
            points = new ArrayList<>();
            stroke.setPoints(points);
        }
        if (points.size() >= MAX_POINTS_PER_STROKE) {
            return; // a single stroke cannot grow without bound
        }

        if (event.getPoints() != null && !event.getPoints().isEmpty()) {
            for (StrokePoint point : event.getPoints()) {
                if (point == null) {
                    continue;
                }
                if (points.size() >= MAX_POINTS_PER_STROKE) {
                    return;
                }
                if (points.isEmpty() || !samePoint(points.get(points.size() - 1), point.getX(), point.getY())) {
                    points.add(new StrokePoint(point.getX(), point.getY()));
                }
            }
            return;
        }

        if (event.getX() != null && event.getY() != null && (points.isEmpty() || !samePoint(points.get(points.size() - 1), event.getX(), event.getY()))) {
            points.add(new StrokePoint(event.getX(), event.getY()));
        }
    }

    private boolean samePoint(StrokePoint point, Double x, Double y) {
        return Double.compare(point.getX(), x) == 0 && Double.compare(point.getY(), y) == 0;
    }

    private static class RoomWhiteboardState {
        private final Map<String, StrokeSnapshot> activeStrokes = new ConcurrentHashMap<>();
        private final List<StrokeSnapshot> committedStrokes = new ArrayList<>();
        private final AtomicLong version = new AtomicLong(0L);
        /** Version of the snapshot this state was loaded from; nothing to save if unchanged. */
        private long loadedVersion;
        /** Set (under the lock) when the room is closed or discarded; holders must reload. */
        private boolean closed;
        /** Stencils still being sent -> when to stop waiting for their last batch. Guarded by the lock. */
        private final Map<String, Long> arrivingStencils = new HashMap<>();

        private boolean isStencilArriving(long nowMillis) {
            arrivingStencils.values().removeIf(until -> until <= nowMillis);
            return !arrivingStencils.isEmpty();
        }
    }
}
