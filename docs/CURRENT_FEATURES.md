# Current Features and Knowledge Base

## Project Overview
3P-Doodle is a room-based realtime collaborative drawing platform with a React frontend and Spring Boot backend. Authentication is handled by Supabase Auth, while application data is stored in Supabase PostgreSQL.

## Currently Implemented Features

### Authentication and User Provisioning
- Supabase OAuth-based authentication on the frontend.
- Spring Boot resource server validates Supabase-issued JWTs.
- Backend auto-provisions local `users` records from JWT claims on room actions.

### Room Management
- Create room via `POST /room/create`.
- Join room via `POST /room/join`.
- Check room status via `GET /room/status`.
- Leave room via `POST /room/leave`.
- Room lifecycle persisted in PostgreSQL via JPA.

### Realtime Collaboration
- WebSocket/STOMP endpoint at `/ws` with SockJS fallback.
- STOMP `CONNECT` bearer token is decoded server-side and bound to the websocket principal.
- Room-scoped drawing topic: `/topic/draw/{roomCode}`.
- Room-scoped room-status topic: `/topic/room/{roomCode}`.
- Backend-authoritative whiteboard state management.
- Whiteboard snapshot retrieval via `GET /whiteboard/state?roomCode=...`.

### Whiteboard Sync Model
- Clients send draw commands to `/app/draw`.
- Backend derives draw identity from the authenticated websocket principal instead of trusting the client payload.
- Backend validates room membership before applying changes, using an in-memory membership cache (`RoomMembershipCache`), so draw events don't query the database.
- Backend maintains in-memory active and committed stroke state per room.
- Authoritative snapshots are persisted to PostgreSQL after `END`, `UNDO`, and `CLEAR` events, by a background writer outside the room lock (latest state wins per room). With `RABBITMQ_ENABLED=true`, the writer publishes `SnapshotMessage`s to the durable `whiteboard.snapshots` queue. `SnapshotListener` (one consumer per instance) saves them through `saveSnapshotIfNewer`, a conditional `UPDATE ... WHERE version < :v`, so concurrent or out-of-order consumers can't roll a board back. Failures are retried 3 times (500 ms initial backoff, x2), then dead-lettered to `whiteboard.snapshots.dlq`. If a publish fails, the writer saves directly.
- Frontend loads authoritative whiteboard state from backend instead of syncing from another client.

### Scalability Preparation
- Redis pub/sub integration is wired and controlled by `REDIS_ENABLED` / `app.redis.enabled`.
- Local in-process broadcaster remains available as fallback when Redis is disabled.
- Redis fanout channel defaults to `whiteboard-events`.
- Room affinity (not set up): clients connect with `/ws?room=CODE` so a load balancer can route by room. Each room's state lives in one instance's memory, so two instances serving the same room would overwrite each other's snapshots unless the balancer pins a room to one instance. No balancer config for this is in the repo.

### Frontend Latency Improvements
- Removed client-to-client whiteboard sync requests.
- Replaced polling loop in `OptionScreen` with websocket room-status subscription after initial bootstrap.
- Drawing input now uses pointer events.
- Move events are buffered and flushed on a short interval instead of being emitted on every pointer movement.
- Whiteboard protocol now supports batched point payloads for `MOVE` and `END` events, reducing websocket message overhead.

## Known Limitations
- Draw events now support point batching, but snapshots are still stored as full stroke JSON rather than compressed deltas.
- Room status still performs one initial REST bootstrap before websocket subscriptions begin.
- Snapshot writes are asynchronous. If an instance crashes, up to one not-yet-published snapshot per room (normally milliseconds) can be lost. Once a snapshot is in RabbitMQ, it survives instance crashes.
- Nothing consumes the dead-letter queue yet. Inspect it with `rabbitmqctl list_queues name messages`. A graceful shutdown flushes pending saves for up to 10 s.
- The Jenkins pipeline is still blue/green (one live container). Two-instance serving needs both containers kept running behind a load balancer that routes by room (not set up).
- Focused unit tests now cover whiteboard stroke persistence, user-scoped undo behavior, and room membership rejection.
- Redis path verified end to end (2026-11-14, `loadtest/run-load-tests.sh two-instance`). With two instances sharing Redis and RabbitMQ, every event drawn on :8080 reached a listener on :8082: 188,800 of 188,800 and 377,600 of 377,600, cross-instance p95 10–12 ms (p99 15 ms warm, 628 ms on the first cold run), 0 errors, 0 out-of-order. The RabbitMQ snapshot queue drained to 0 with 2 consumers, and the DLQ stayed at 0. The results are in `loadtest/README.md`.
- Live two-browser drawing sync and the subscribe-time room-authorization check have not yet been manually verified end-to-end (backend unit/context tests pass, but these require a running frontend + two authenticated sessions to confirm).
- `getRoomStatus` still does not report room expiry explicitly. A waiting user whose room has passed the 10-minute join window will keep seeing `WAITING` with a dead code until they click "Get My Code" again (which now correctly issues a fresh code, per the fix below), rather than being proactively told the code expired.

## Configuration Notes

### Backend Environment Variables
- `DB_USERNAME`
- `DB_PASSWORD`
- `DB_ISSUER_URI`
- `REDIS_ENABLED`
- `REDIS_HOST`
- `REDIS_PORT`
- `REDIS_PASSWORD`
- `REDIS_CHANNEL`
- `REDIS_ROOM_CHANNEL`
- `DB_POOL_SIZE`, `DB_POOL_MIN_IDLE`
- `JPA_SHOW_SQL`, `SECURITY_LOG_LEVEL`, `APP_LOG_LEVEL`
- `RABBITMQ_ENABLED`, `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USER`, `RABBITMQ_PASSWORD`

### Important Architecture Notes
- Supabase remains the authentication provider and Postgres host.
- Whiteboard synchronization authority now lives on the Spring Boot server.
- Redis pub/sub is used for cross-instance event fanout, not durable recovery.
- Durable whiteboard recovery is provided by persisted PostgreSQL snapshots.

## Change Log

### 2026-09-04
- Added backend-authoritative whiteboard state service.
- Added `whiteboard_snapshots` persistence model and repository.
- Added `GET /whiteboard/state` endpoint.
- Added Redis-backed whiteboard broadcaster/subscriber with local fallback.
- Refactored whiteboard frontend to load server snapshots instead of peer sync.
- Replaced repeated option-room polling with websocket room status updates after bootstrap.
- Hardened websocket authentication by binding the STOMP bearer token to the socket principal.
- Added STOMP SUBSCRIBE-time authorization: users can no longer subscribe to `/topic/draw/{roomCode}` or `/topic/room/{roomCode}` for rooms they do not belong to.
- Added focused backend tests for whiteboard state transitions.
- Optimized the whiteboard protocol to send batched point payloads instead of single-point move updates.
- Fixed a bug where a user's own echoed `MOVE` events (broadcast back to the sender) could be re-applied and corrupt local point ordering; own `MOVE`/`END` echoes are now skipped after updating version tracking.
- Extended Redis pub/sub fanout to room lifecycle events (`PAIRED`/`NO_ROOM`) via a new `RoomRealtimeBroadcaster` abstraction (local + Redis implementations), so room-status updates now scale across instances the same way draw events do.
- Narrowed transactional scope in `WhiteboardStateService`: `START`/`MOVE` events no longer open a Spring-managed database transaction; only actual snapshot persistence does, relying on Spring Data JPA's per-call transaction management.
- Fixed a startup failure where `WhiteboardStateService` required an injected `ObjectMapper` bean that isn't guaranteed to exist in this project's Spring context; it now owns its own `ObjectMapper` instance internally.
- Removed dead code: unused `SendToUser`/`AbstractAuthenticationToken` imports and the unimplemented `DrawEventType.SNAPSHOT` enum value.
- Consolidated Redis configuration to a single `app.redis.*` property namespace (removed redundant `spring.data.redis.*` duplication).
- Verified: application now starts successfully end-to-end (JPA schema migration, Hikari pool, STOMP broker, security filter chain) with `REDIS_ENABLED` unset/false.
- Verified: `mvn test` passes in full — `BackendApplicationTests` (full Spring context load) and all `WhiteboardStateServiceTest` cases (stroke persistence on END, user-scoped undo, room-membership rejection) are green.
- Fixed a Mockito `UnnecessaryStubbingException` in `WhiteboardStateServiceTest`: the shared `snapshotRepository.findByRoomCode` stub in `setUp()` is now `lenient()` since not every test case reaches the snapshot lookup (e.g. requests rejected at room-membership validation).
- Fixed a pre-existing room-lifecycle bug: `createRoom()` returned a user's existing room code indefinitely without checking whether it had passed the 10-minute join-expiry window, so a user could be shown a dead room code forever until someone tried to join it and got rejected. `createRoom()` now deletes an expired, still-unpaired room and issues a fresh code automatically. Extracted the expiry check into a shared `isExpired(Room)` helper reused by `joinRoom()`.
- Fixed the same class of bug on the join side: `joinRoom()` previously threw `"You are already in a room"` for **any** existing room association, even a stale/expired one that was never actually joined by a second user. It now auto-cleans an expired, still-unpaired existing room instead of hard-blocking the join attempt.
- Hardened `leaveRoom()` and `joinRoom()` so a realtime notification failure (`RoomRealtimeNotifier.publishRoomStatus`) can never silently roll back the underlying `@Transactional` state change, since both methods call the notifier as their last step before returning.
- Added diagnostic logging (`RoomService` via SLF4J) around room deletion in `leaveRoom()` and the "already in a room" path in `joinRoom()`, printing the exact room code and participant IDs involved, to make this class of pairing/leave issue debuggable from server logs going forward.
- Fixed a real frontend bug: the room-creator's waiting screen (`AuthSuccess.tsx`) only fetched `/room/status` once on mount and never listened for the partner joining, so the creator could be stuck on "Waiting for friend to join..." indefinitely even after the partner successfully paired. `AuthSuccess.tsx` now subscribes to `/topic/room/{roomCode}` (same pattern already used by `OptionScreen.tsx`/`PlaygroundPage.tsx`) while in the `WAITING` state and reacts to the server-pushed `PAIRED` event.
- Fixed a critical whiteboard sync bug: `WhiteboardSnapshot.snapshotJson` was mapped with `@Lob`, which made Hibernate use PostgreSQL's Large Object API to read/write it. Supabase's connection goes through PgBouncer, which is incompatible with that API (`"Large Objects may not be used in auto-commit mode"`), so every snapshot save on `END`/`CLEAR`/`UNDO` threw an exception - meaning stroke-completion, undo, and clear events never got broadcast to other clients at all, breaking realtime drawing sync. Removed `@Lob`; the field is now bound as a plain `String` against its existing `TEXT` column (no DB migration needed).
- Hardened `WhiteboardStateService.applyEvent()` so a snapshot persistence failure can never again silently prevent the authoritative draw event from being broadcast - live sync and durable persistence are now independent failure domains.
- Hardened `WhiteboardStateService.loadRoomState()` so a corrupted or unreadable legacy snapshot row (e.g. one written before the `@Lob` fix) degrades to an empty board with a logged error instead of permanently failing every future load/draw for that room (previously, `computeIfAbsent` would never cache a result and would retry the same failure on every single event).

### 2026-11-13 (performance)
- Room membership cached in memory (`RoomMembershipCache`) instead of one `findByRoomCode` query per draw event and per room-topic SUBSCRIBE. Invalidated after commit on join/leave/expired-room cleanup, and on every instance via the Redis room-status channel. 30 s TTL backstop. A cache miss falls through to the DB, so a just-joined user is never rejected.
- Snapshot saves moved off the room lock onto a 2-thread background writer. Each room has at most one writer at a time, so saves stay ordered, and bursts are merged into one save of the newest state.
- Added RabbitMQ snapshot persistence (`RABBITMQ_ENABLED`, off by default): `RabbitConfig` (exchange, durable queue, DLX/DLQ), `SnapshotPublisher`, `SnapshotListener`, `SnapshotMessage`. The writer publishes instead of saving. The version check is an atomic repository `updateIfNewer`, not read-then-save, which would race between consumers on two instances. A publish failure falls back to a direct save.
- Verified against a real RabbitMQ 3.13 container: the queue, DLQ, exchanges and bindings are declared with the dead-letter arguments, and both instances consume. Under the 2026-11-14 two-instance load test, the queue drained to 0 after each run with nothing dead-lettered.
- Jenkins: `Ensure Shared Infrastructure` starts a `3p-doodle-rabbitmq` container (persistent volume, fixed hostname) when the env file sets `RABBITMQ_ENABLED=true`. It requires a non-guest `RABBITMQ_USER`/`RABBITMQ_PASSWORD`. The env file must also set `RABBITMQ_HOST=3p-doodle-rabbitmq`.
- The frontend sends `?room=CODE` on the SockJS URL so a load balancer can route by room.
- Hot-path logging reduced: per-draw-event and per-broadcast logs moved to DEBUG, `show-sql` off by default (`JPA_SHOW_SQL`), Spring Security logging at INFO (`SECURITY_LOG_LEVEL`).
- Hikari pool size configurable (`DB_POOL_SIZE`, default still 8). The Supabase pooler limit is shared by all instances.
- Fixed three message-ordering bugs found by the load test. **(1)** Each STOMP session's inbound messages ran on a thread pool without ordering. At 1000 drawers, 2,807 MOVE batches were handled out of order, and an END handled before its START threw an NPE in `applyStart`, which read `x`/`y` that END doesn't carry. Fixed with `StompEndpointRegistry.setPreserveReceiveOrder(true)`, and `applyStart` now takes the first point from the batch. **(2)** Outbound broadcasts per session were unordered (76 out of order at 1000 drawers). Fixed with `setPreservePublishOrder(true)`. **(3)** `RedisMessageListenerContainer` ran each pub/sub message on its own thread, which reordered strokes even with 2 users in Redis mode, the production default. Fixed with a single dispatch thread. All three now show 0 out-of-order events.
- `app.redis.host` / `app.redis.port` now default to `localhost` / `6379`. An empty `REDIS_PORT` used to fail startup even with Redis disabled.
- Added k6 load tests (`loadtest/draw-latency.js`, `loadtest/ws-connections.js`) and a two-instance Redis harness (`loadtest/two-instance.sh`). Results go in `loadtest/README.md`.

### 2.0.0-latest (2026-09-04 Update)
- **Redis Serialization Fix**: Fixed Redis pub/sub silent failures by replacing `@class`-dependent `GenericJackson2JsonRedisSerializer` on `MessageListenerAdapter` with explicit `StringRedisSerializer` wire format + Jackson `ObjectMapper` (de)serialization in subscriber services.
- **Dependency & Architecture Refactoring**:
  - Removed single-method pass-through `RoomRealtimeNotifier` wrapper class; `RoomService` now directly uses `RoomRealtimeBroadcaster`.
  - Registered a central, explicit `ObjectMapper` `@Bean` in `SecurityConfig` to fix dependency injection errors across `WhiteboardStateService` and `WebSocketConfig` without triggering circular dependency loops.
  - Corrected `pom.xml` dependencies for Jackson (`jackson-databind`) to compile-scope, removing invalid hardcoded version tags.
- **Drawing Quality Improvements**:
  - Replaced straight polygonal `lineTo` segment rendering on HTML5 Canvas in `PlaygroundPage.tsx` with quadratic midpoint curve smoothing (`quadraticCurveTo`), round line caps, and round line joins.
  - Fixed choppy line rendering for both local drawing inputs and remote WebSocket/Redis synced stroke events.
- **State Snapshot Persistence & Reconnection**:
  - Enhanced `WhiteboardStateService` snapshot saving: committed strokes and active in-progress strokes are included when persisting to PostgreSQL, preventing state loss on concurrent browser refreshes.
  - Cleaned up frontend STOMP handler: removed obsolete/unhandled `SYNC_REQUEST` messages, making `GET /whiteboard/state` the sole authority for board snapshot restoration on client refresh.

