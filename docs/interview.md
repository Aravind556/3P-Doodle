# 3P-Doodle: Interview Notes

Questions an interviewer is likely to ask about this project, with a short answer to say first and the details behind it. Every section separates what is **built** from what is **design only** (not built). Code references are relative to `Backend/src/main/java/com/_P_Doodle/Backend/` unless a path says otherwise.

---

## 1. The project in 30 seconds

A real-time whiteboard for two people. Each room has a 6-character code and exactly two members. The backend is **server-authoritative**: it keeps the real board in memory, validates every draw event, versions every change, and broadcasts it. Boards are saved to PostgreSQL as snapshots in the background, so the draw path never waits on the database.

**Stack:** React + Canvas, Spring Boot 4 (Java 21), STOMP over WebSocket, Redis pub/sub, RabbitMQ (optional), Supabase Postgres + Supabase Auth, Bucket4j rate limiting, Jenkins blue/green deploys behind Nginx.

**Measured** (`docs/findings.md`, one laptop): one instance handled 1,000 concurrent drawers, about 30,000 events/s, p99 88 ms, with no lost or out-of-order events. Two instances over Redis delivered 377,600 of 377,600 events across instances.

---

## 2. Why this architecture?

**Short answer:** Drawing needs very low latency and a lot of messages. Saving needs to be reliable. I kept those two paths apart: drawing runs in memory, and saving happens in the background.

1. **Server-authoritative state.** The server keeps the real board, validates every event, and versions every change. Undo, clear and reconnect all work against one source of truth, and a client can't corrupt the board.
2. **Board in memory; database only for snapshots.** 30k events/s can't hit a database whose pool is 8 connections (shared by all instances). Room membership is cached too, so `START`/`MOVE`/`END` never touch the database.
3. **Background, merging writer.** The room lock covers only the in-memory copy. JSON serialization and saving run on writer threads, so a slow database never delays a broadcast. If a room changes 10 times during one save, only the newest snapshot is written.
4. **Atomic "only if newer" save.** `UPDATE ... WHERE room_code = ? AND version < ?` in `Repository/WhiteboardSnapshotRepository.java`. Retries, duplicate deliveries and out-of-order consumption can never roll a board back, with no distributed locks needed.
5. **Feature flags per piece of infrastructure.** `REDIS_ENABLED` and `RABBITMQ_ENABLED` let the same code run as one simple instance or as several.

---

## 3. Why each component?

| Component | Why |
|---|---|
| **STOMP over WebSocket** | Two-way, low latency, with topics (`/topic/draw/{room}`) and private queues (`/user/queue/errors`) built in. Spring supports it directly, so no custom protocol. |
| **Redis pub/sub** | Carries live events between backend instances. Lowest-latency option and stores nothing, which suits short-lived draw events. Also clears the membership cache on every instance when someone joins or leaves. |
| **RabbitMQ** | Reliable background saving: durable queue, retries, dead-letter queue. Optional; without it the writer saves directly to Postgres. |
| **PostgreSQL (Supabase)** | Rooms, users and snapshots are relational, with constraints (unique room code) and row locks for joining (`@Lock(PESSIMISTIC_WRITE)` in `RoomRepository`). |
| **Supabase Auth, backend as OAuth2 resource server** | No passwords stored and no tokens issued by us. The backend only verifies JWTs, the same way for REST and for the websocket `CONNECT`. |
| **Bucket4j** | Token-bucket rate limits per IP and per user (for example, 200 draw events per second per user). Protects against abuse and room-code guessing. |
| **Jenkins blue/green + Nginx** | Deploys without downtime: the new container must pass `/health` before Nginx switches to it, and there's a rollback stage. |

---

## 4. Why RabbitMQ and not Kafka?

**Short answer:** The job is a task queue, not an event stream. Each snapshot has to be written once, by whichever instance is free, with retries and a place for failures. RabbitMQ does that out of the box. Kafka is built for high-volume event logs you can replay, and I didn't need that.

- **What the queue carries.** Not draw events. Board snapshots, only after `END`, `CLEAR` or `UNDO`, and already merged per room. The volume is low.
- **Competing consumers.** Every instance listens on `whiteboard.snapshots`, and RabbitMQ gives each message to exactly one consumer. Kafka can do this with consumer groups, but needs partition planning.
- **Retries and a dead-letter queue are config, not code.** 3 attempts (500 ms, then 1 s), then `whiteboard.snapshots.dlq`. See `application.yml` and `Config/RabbitConfig.java`. In Kafka I'd build retry topics and a DLQ myself.
- **Ordering doesn't matter.** The "only if newer" update means an old snapshot can never overwrite a newer one, so Kafka's ordered partitions buy nothing here.
- **Simpler to run.** One container with a volume, against Kafka brokers, partitions and retention settings.
- **When I'd pick Kafka:** if I stored every stroke as an event log, for replaying a session, analytics, or rebuilding a board after a crash. That's a log-and-replay problem.

**Why not Redis for the queue too?** Redis pub/sub is fire-and-forget: if nobody is listening, the message is gone. Fine for live draw events, not for data that must be saved. RabbitMQ keeps messages on disk until a consumer acknowledges them.

---

## 5. Redis pub/sub vs the RabbitMQ queue

Browsers never talk to Redis. Each browser holds a websocket to one backend instance. Redis lets instance 1 reach users connected to instance 2.

```
User A ──WS──▶ Instance 1 ──publish──▶ Redis channel "whiteboard-events"
                                              │
                            ┌─────────────────┴─────────────────┐
                            ▼                                   ▼
                       Instance 1                          Instance 2
                  (local /topic/draw/{room})          (local /topic/draw/{room})
                            │                                   │
                         User A                              User B
```

- `Service/RedisWhiteboardRealtimeBroadcaster.java` publishes; `Service/RedisWhiteboardMessageSubscriber.java` (on every instance) forwards to local subscribers. The sender's own instance also gets its event back through Redis.
- With `REDIS_ENABLED=false`, `Service/LocalWhiteboardRealtimeBroadcaster.java` sends straight to the local topic.

| | Redis pub/sub | RabbitMQ queue |
|---|---|---|
| Carries | Every draw event | Board snapshots |
| Delivery | **Fan-out:** every instance gets every message | **Work queue:** one instance gets each message |
| Purpose | Live updates reach users on any server | Save to Postgres once, reliably |
| If missed | Lost (nothing stored) | Kept on disk, retried, then dead-lettered |

**Interview line:** "Redis fans live draw events out to every backend instance. RabbitMQ is a work queue for saving snapshots, where each one is processed once, with retries."

---

## 6. What is saved, and what is redrawn?

- **Saved: the whole board.** `PendingSnapshot` holds every stroke plus the version number, serialized to JSON and stored as one `TEXT` row per room, replacing the previous one. Any single snapshot is a complete board, so skipping or losing an older one loses nothing.
- **Live: only changes.** The partner receives individual `START`/`MOVE`/`END` events and appends points (`handleIncomingDrawEvent` in `Frontend/src/pages/PlaygroundPage.tsx`).
- **Snapshot use:** only when a room is opened, refreshed or reconnected (`GET /whiteboard/state`). The client calls it on every websocket (re)connect.
- **Rendering:** the network sends changes, but `redrawCanvas()` clears and redraws every stroke the client holds on each event. Fine for small boards; cost grows with stroke count. Improvement (not built): draw finished strokes once onto a background canvas and redraw only strokes in progress.

**Does turning RabbitMQ off overload the database?** No. RabbitMQ doesn't reduce the number of writes; consumers still write every snapshot. It moves the write. Load is limited either way by merging (one pending snapshot per room) and by only 2 writer threads per instance. If the database slows down, more merging happens, so there are fewer writes, not more. Without RabbitMQ you lose durability of queued work, the retries and DLQ, and spreading writes across instances.

---

## 7. What if the queue is full?

**Short answer:** The queue has no length limit. It grows until RabbitMQ hits its memory or disk limit, then the broker stops accepting publishes. Drawing still works, because publishing runs on background threads.

- No `x-max-length` is set, so RabbitMQ blocks publishers at its memory limit (about 40% of RAM by default in 3.13) or when disk is low.
- Publishing happens on the 2 `snapshot-writer` threads. If they block, live drawing and broadcasts carry on.
- The in-app backlog stays small: one pending snapshot per room, newest replaces older. Memory grows with active rooms, not with events.
- Queue and messages are durable, and the broker has a Docker volume, so a broker restart keeps queued snapshots.

**Gap:** a broker that blocks without throwing never triggers the fallback (it only runs on `AmqpException`). **Fix (not built):** max length with `overflow: reject-publish` plus publisher confirms with a timeout, so a rejected publish throws and the existing direct-to-Postgres fallback runs.

---

## 8. What if something stops working?

| Failure | What happens | Code |
|---|---|---|
| **RabbitMQ down** | Publish throws `AmqpException`; the writer saves directly to Postgres. Users notice nothing. | `persistState` in `Service/WhiteboardStateService.java` |
| **Snapshot consumer fails** (DB down) | 3 retries, then the dead-letter queue. A later snapshot usually replaces it anyway. | `application.yml`, `Config/RabbitConfig.java` |
| **Postgres down** | Drawing in open rooms continues (no DB on the draw path). Saves fail and are logged. A room isn't freed from memory until its save succeeds. Loading a room not in memory returns "try again", never an empty board. | `closeRoom`, `loadRoomState` |
| **Redis down** | The stroke is applied on the server, but the broadcast fails: the sender gets an error, the partner misses the stroke until reload. Lettuce reconnects automatically. | `DrawController.handleDrawError` |
| **Instance crashes** | Websockets drop; in-memory boards fall back to their last snapshot (usually just the stroke in progress is lost). Clients reconnect every 5 s and reload the board. | `Frontend/src/lib/realtime.ts` |
| **Normal shutdown / deploy** | Pending snapshots are flushed first (up to 10 s). | `@PreDestroy shutdown()` in `WhiteboardStateService` |
| **Bad deploy** | Blue/green: `/health` must pass before Nginx switches; rollback stage exists. | `Backend/Jenkinsfile` |
| **Rate limiter bug** | Fails open: the request is allowed and the error logged. | `Security/RateLimit/RateLimitService.java` |

---

## 9. Background workers

| Worker | Where | What it does |
|---|---|---|
| `snapshot-writer-1/2` (2 threads) | `Service/WhiteboardStateService.java`: `newPersistExecutor()`, `schedulePersist()`, `drainRoom()` | Serializes the board and publishes to RabbitMQ or writes to Postgres. Keeps DB work off the draw path. |
| `room-closer` (1 thread, scheduled) | `Service/RoomPresenceTracker.java`: `scheduleClose()`, `tryClose()` | When the last viewer leaves, waits 30 s (`app.rooms.close-grace-seconds`), then saves and frees the board. Retries every 60 s if the save fails. |
| `redis-pubsub-dispatch` (1 thread) | `Config/RedisConfig.java`: `redisDispatchExecutor()` | Forwards Redis messages to local websocket subscribers. Must stay 1 thread to keep order (load tests showed reordering with more). |
| RabbitMQ consumer | `Service/SnapshotListener.java` (`@RabbitListener`) | Reads snapshot messages and calls `saveSnapshotIfNewer()`. |
| STOMP inbound/outbound pools (Spring) | `Config/WebSocketConfig.java` | Run the auth interceptor and `DrawController`, and send to client sockets. `setPreserveReceiveOrder` / `setPreservePublishOrder` keep each session in order. |

**Not background (runs inline):** membership cache 30 s TTL (checked on read), rate-limit bucket sweep (every 5,000 new keys), expired-room deletion (when that user next lists/creates/joins), error-message throttling. There is no `@Scheduled` in the code.

---

## 10. Single points of failure

Production runs every piece as **one Docker container on one host**.

| Component | If it fails | Handled | Fix |
|---|---|---|---|
| **Host machine** | Everything | No | Several hosts or managed services |
| **App container** (one live container) | All users disconnect; boards fall back to last snapshot | Snapshots each stroke end, flush on shutdown, client reload | Several instances with room routing (section 11) |
| **Redis** | **Live sync stops, even with one instance** (with Redis enabled, every event goes through it) | Auto-reconnect | Managed Redis / Sentinel, or `REDIS_ENABLED=false` for one instance |
| **RabbitMQ** | Mostly nothing | Falls back to direct Postgres write | Covered, except the silent-blocking gap |
| **Nginx** | No traffic | No | Second proxy or cloud load balancer |
| **Postgres** | Open rooms keep drawing; create/join/open/save fail | Draw path DB-free; rooms freed only after saving | Depends on Supabase plan |
| **Supabase Auth** | New logins fail | Existing tokens work until expiry (keys cached) | Out of our control |

**Interview line:** "The biggest single point of failure is the host, then Redis, which sits on the live path even with one instance. RabbitMQ isn't one, because writes fall back to Postgres."

---

## 11. Is it horizontally scalable?

**Short answer: not as it stands, but the workload is easy to scale.** Each room has 2 users and rooms are independent, so they can be split across servers. Two changes are needed first.

### Why Redis pub/sub alone isn't enough

Redis keeps the **screens** in sync, not the **boards on the servers**. `RedisWhiteboardMessageSubscriber` only forwards events to clients; it doesn't apply them to the receiving instance's board. And today there is no exclusive owner: any instance that gets a request for a room loads its own copy.

User A on instance 1, User B on instance 2:

| Step | Instance 1's board | Instance 2's board | Screens |
|---|---|---|---|
| Both load the room | v10 | v10 | match |
| A draws stroke X | X added, **v11** | no X, v10 | both show X |
| B draws stroke Y | no Y, v11 | Y added, **v11** | both show X and Y |
| Both save | v11 = [X] | v11 = [Y] | |

The database keeps only the first v11. **One user's stroke is lost** on the next refresh. Undo and clear also break (instance 2 can't undo a stroke it never saw).

Having every instance apply every event doesn't fix it: each instance assigns versions on its own, so two simultaneous events can be applied in different orders and the boards drift apart. A room needs **one place that decides the order**.

### What already scales

REST, JWT checks, the DB-free draw path, and snapshot consumers (any instance can save any room safely).

### What's needed (design only, not built)

1. **One owner per room via consistent hashing** (section 12).
2. **An ownership lease with a fencing token** for handoffs (section 12).

### Limits that appear after that

| Limit | Why | Fix |
|---|---|---|
| One Redis channel, one dispatch thread per instance | Every instance handles every room's events; total throughput capped by one thread (saturation point not measured) | With room routing, draw events stay local and skip Redis entirely |
| Postgres connections | 8 per instance against one shared pooler limit | Smaller pools, PgBouncer sizing, bigger plan |
| Postgres write volume | Whole board saved on every `END`/`CLEAR`/`UNDO` | Save less often, store changes instead of full boards, shard |
| Rate limits per instance | N instances allow N times the limit | Buckets in Redis (Bucket4j supports it) |
| Single Redis / RabbitMQ / Nginx | Shared single points of failure | Managed or HA versions |
| JVM warm-up | New instance slow for ~1 s (300–470 ms tail) | Warm the draw path before `/health` reports ready |

---

## 12. How room ownership works (design only)

### Who decides the owner?

Nobody chooses it; it's computed. Consistent hashing puts instances on a ring (each at ~100 positions, "virtual nodes", for even spread) and puts each room at `hash(roomCode)`. **The owner is the first instance clockwise from the room.** Both users connect with `/ws?room=ABC123` (the frontend already sends this), Nginx computes the same hash, and both land on the same instance. In Nginx: `hash $arg_room consistent;`. No storage and no coordination: every load balancer that knows the instance list gets the same answer. Adding or removing an instance moves only the neighbouring rooms (plain `hash % N` would move almost all).

**Many rooms on one instance is normal.** 3 instances and 300 rooms means about 100 each. Each room has its own board object and its own lock (`synchronized (state)` in `applyEvent`), so rooms on the same instance run in parallel. Only the two users of the same room take turns.

### How order is decided inside a room

A lock, not timestamps. Both users' events reach the owner; whichever takes the room lock first becomes version 11, the other version 12. Every client sees that order. This already works today on a single instance.

**Why not timestamps?**
- The conflict isn't about simultaneity. In the table in section 11, strokes minutes apart still get lost, because the two instances hold **different boards**. A timestamp only picks which whole board wins; it can't combine them.
- Clocks on different machines drift (milliseconds to tens of milliseconds, even with NTP), and client clocks can be set to anything.
- Timestamps *could* work if strokes were **merged** by `strokeId` instead of whole boards being overwritten, with tombstones for undo and clear. That is the CRDT approach; it needs no owner but makes undo and clear much harder.

### The lease: enforcing one owner during transitions

The hash decides the owner. A Redis lease **enforces** it while the hash answer is changing (an instance added, one draining for deploy, two load balancers with different instance lists):

1. Before loading a room: `SET room-owner:{code} {instanceId} NX PX 15000`, renewed every few seconds.
2. If another instance holds it, don't load the board; tell the client to reconnect (or forward it).
3. Planned handoff: the old owner saves, releases the key, and closes its sockets for that room; the new owner claims and loads from Postgres.
4. **Fencing token:** each claim gets an increasing number stored with every snapshot save. An old owner that froze (long GC pause) and lost its lease gets its late writes rejected. The existing `version < :version` check could be extended to compare it.

**Alternative:** first come, first served (whoever first gets a request claims the lease; everyone else looks it up and redirects). Works, but every connection needs a lookup and maybe a redirect. Hashing routes correctly up front, so the lease is only a safety net.

### Can the two users end up on different instances?

- **Steady state: no.** Same hash, same owner.
- **When an instance is added: yes, unless handled.** Hashing applies only at connect time, so existing websockets don't move. User A stays on the old instance; User B reconnects and lands on the new one. Fix: the old owner saves, releases the lease, and closes sockets for rooms it no longer owns.

### When the owner dies

No election; the ring picks the next owner:

1. The instance dies; both websockets drop.
2. Nginx's health check removes it from the ring.
3. Both clients reconnect with `?room=ABC123`; the hash now gives the next instance clockwise, so both reach the same new owner.
4. The new owner claims the lease and loads the last Postgres snapshot. Only strokes in progress are lost.

A dead owner can't release its lease, so the new owner waits for it to expire. **Short TTL** = faster failover but risk of taking the lease from a frozen-but-alive owner (fencing makes that safe). **Long TTL** = safer but users wait longer. If even in-progress strokes must survive a crash, you need a shared event log (Redis Streams or Kafka): write each event before applying it, and the new owner replays from the last snapshot.

### Redis after room routing

Draw events no longer need Redis: both users are on the owner, which broadcasts locally. Redis stays for **coordination**, because REST calls aren't room-routed (`POST /room/join` carries the code in the body and can land anywhere):

- Clearing the owner's membership cache when someone joins or leaves (`room-events` channel).
- Room status pushes (`PAIRED`, `NO_ROOM`, `PARTNER_LEFT`) from whichever instance handled the REST call.
- The ownership lease.

**Interview line:** "Nobody chooses the owner; consistent hashing maps the room code to an instance. A lock orders events inside a room. A Redis lease with a fencing token guards transitions. If the owner dies, the hash points both users to the next instance, which reloads from Postgres. After that change, Redis carries coordination, not draw traffic."

---

## 13. If room routing removes Redis from the draw path, why do so many collaborative apps use Redis pub/sub for live changes?

**Short answer:** Room routing works here because a room is tiny (2 users) and the server holds the state. Many apps don't have one or both of those, and then pub/sub is the only way to reach every user.

1. **Big rooms.** A chat channel, a live stream or a document with hundreds of viewers can't fit on one instance's connections. Users of one room are spread across servers, so an event has to fan out to all of them. 3P-Doodle has exactly 2 users per room, so pinning a room to one server is cheap.
2. **Stateless servers are simpler.** Many apps keep state in a database, in Redis, or in a CRDT on the clients, and their servers are plain relays. Any user can connect to any server through a simple round-robin load balancer, autoscaling just adds servers, and failover is trivial. Pub/sub is how relays reach each other. Room routing needs sticky routing, rebalancing, leases and handoffs.
3. **Events that don't come from the room.** Notifications, presence, and events from background jobs or other services have to reach whichever server holds the user's socket. Pub/sub lets any process publish without knowing where the user is connected.
4. **Redis is already there.** It's usually deployed for sessions, caching, rate limits and locks, so using it for pub/sub adds no new infrastructure.

**The trade-off:**

| | Owner per room + room routing (this design's next step) | Stateless relays + pub/sub (common elsewhere) |
|---|---|---|
| Ordering | Simple: one lock per room | Needs a sequencer or CRDT |
| Routing | Sticky by room; rebalancing and leases | Any server, round-robin |
| Room size | Must fit one instance | Any size |
| Latency | Lowest: no broker hop | Extra hop through Redis |
| Failover | Reload from snapshot; lease wait | Reconnect anywhere |

**Shared cursors** (not in this app) would follow the same rule: with room routing they stay local to the owner; with stateless relays they go through pub/sub. Cursors are a good fit for pub/sub either way: frequent, tiny, and fine to drop.

**Interview line:** "Pub/sub is the default when rooms are big or servers are stateless, because then a room's users are spread across servers. My rooms have two users and a server-authoritative board, so pinning each room to an owner is cheaper and gives simpler ordering. Redis then only carries coordination."

---

## 14. Honest gaps to name before they're asked

- Production runs **one** live container; two instances were load-tested but room routing isn't set up.
- Nothing consumes the **dead-letter queue**; it needs an alert or a re-drive job.
- A broker that **blocks silently** never triggers the Postgres fallback.
- A new instance is slow for **about 1 second** (JVM warm-up); the planned fix is warming the draw path before `/health` reports ready.
- One Redis dispatch thread per instance is a throughput ceiling (kept for ordering; partitioning by room hash would fix it).
- Rate limits are per instance.
- `redrawCanvas()` redraws every stroke on each event; cost grows with board size.
