# 3P-Doodle

[![React](https://img.shields.io/badge/Frontend-React_19_%7C_Vite_%7C_TypeScript-61DAFB?logo=react&logoColor=white)](https://react.dev/)
[![Spring Boot](https://img.shields.io/badge/Backend-Spring_Boot_4_%7C_Java_21-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![WebSocket](https://img.shields.io/badge/Realtime-STOMP_%7C_WebSockets-010101?logo=socketdotio&logoColor=white)](https://stomp-js.github.io/)
[![Redis](https://img.shields.io/badge/Broker-Redis_Pub%2FSub-DC382D?logo=redis&logoColor=white)](https://redis.io/)
[![PostgreSQL](https://img.shields.io/badge/Database-Supabase_PostgreSQL-4169E1?logo=postgresql&logoColor=white)](https://supabase.com/)

3P-Doodle is a real-time collaborative whiteboard platform engineered for synchronized paired drawing. It couples a responsive React HTML5 Canvas frontend with a server-authoritative Spring Boot backend, featuring multi-server horizontal scaling through Redis Pub/Sub and durable session snapshot persistence in PostgreSQL.

---

## Key Features

* **Real-Time Synchronized Canvas**: Midpoint quadratic curve smoothing (`quadraticCurveTo`), rounded line caps, and batched point transmission deliver 60 FPS drawing synchronization between paired users without polygonal degradation.
* **Server-Authoritative Engine**: The backend maintains canonical canvas state, stroke versioning, and validates room membership for every draw command (`START`, `MOVE`, `END`, `CLEAR`, `UNDO`).
* **Durable Snapshot Persistence**: Whiteboard snapshots are saved to PostgreSQL at stroke completion and mutation boundaries. A background writer works outside the room lock and merges bursts into one write of the latest state. With `RABBITMQ_ENABLED=true`, it publishes to a durable RabbitMQ queue (`whiteboard.snapshots`) instead. Consumers on every instance write to PostgreSQL with an atomic "only if newer" update. Each message is retried 3 times and then dead-lettered to `whiteboard.snapshots.dlq`. If the broker is unreachable, the writer falls back to a direct save. Clients restore the canvas on refresh or reconnect through the REST state endpoint.
* **DB-Free Draw Path**: Room membership is cached in memory. The cache is cleared on join or leave, across instances via Redis, with a 30 s TTL as a backstop. `START`/`MOVE`/`END` events are validated without a database query.
* **Multi-Server Scalability (Redis Pub/Sub)**: One instance runs with in-memory messaging. Several instances share events through Redis Pub/Sub. Running several instances also needs the load balancer to route all of a room's connections to the same instance (each room's board lives in one instance's memory); the frontend sends `/ws?room=CODE` so a balancer can do that, but no such routing is set up in this repo.
* **Room Lifecycle Management**: Generates 6-character room codes with 10-minute expiry windows, automatic stale-session cleanup, and WebSocket push notifications (`/topic/room/{code}`) on partner connection changes.
* **Token-Hardened Security**: Supabase OAuth integration with backend JWT validation as an OAuth2 Resource Server. STOMP inbound channel interceptors enforce socket principal authentication and subscription-time room authorization.

---

## Architecture

```mermaid
flowchart LR
    subgraph Clients["Clients"]
        U1["User A (Browser)"]
        U2["User B (Browser)"]
    end

    subgraph Edge["Gateway & Auth"]
        SupaAuth["Supabase Auth (OAuth JWT)"]
    end

    subgraph Backend["Spring Boot Cluster"]
        direction TB
        Node1["Backend Node 1<br/>(STOMP Broker)"]
        Node2["Backend Node 2<br/>(STOMP Broker)"]
        Engine["Authoritative Whiteboard Engine<br/>(State, Undo, Versioning)"]
    end

    subgraph Storage["Persistence & Distribution"]
        Redis[("Redis Pub/Sub<br/>(Cluster Fanout)")]
        DB[("PostgreSQL<br/>(Rooms & Canvas Snapshots)")]
    end

    U1 -->|1. Sign in| SupaAuth
    U1 -->|2. REST / STOMP| Node1
    U2 -->|2. REST / STOMP| Node2
    Node1 & Node2 --- Engine
    Engine -->|Publish Draw / Room Events| Redis
    Redis -->|Fanout to nodes| Node1 & Node2
    Engine -->|Persist Snapshots| DB
```

---

## Tech Stack

| Component | Technologies |
|---|---|
| **Frontend** | React 19, TypeScript, Vite, Framer Motion, HTML5 Canvas API, `@stomp/stompjs` |
| **Backend** | Java 21, Spring Boot 4, Spring Data JPA, Spring WebSocket/STOMP, Spring Security (OAuth2 Resource Server), Spring Data Redis, Spring AMQP (RabbitMQ) |
| **Database & Auth** | Supabase PostgreSQL (via HikariCP pooler), Supabase Auth (Google OAuth & JWT) |
| **Realtime Messaging** | STOMP over WebSockets (client-to-server), Redis Pub/Sub (inter-server distribution), RabbitMQ (async snapshot persistence) |

---

## API & Realtime Protocol Reference

### REST Endpoints

| Method | Endpoint | Description | Authentication |
|---|---|---|---|
| `POST` | `/room/create` | Create a new room or return current waiting room | Bearer JWT |
| `POST` | `/room/join` | Join an existing room using a 6-character code | Bearer JWT |
| `GET` | `/room/status` | Fetch current room status and partner information | Bearer JWT |
| `POST` | `/room/leave` | Leave active room and notify paired partner | Bearer JWT |
| `GET` | `/stencils` | List the user's saved stencils (previews only) | Bearer JWT |
| `GET` | `/stencils/{id}` | Load the lines of a saved stencil | Bearer JWT |
| `POST` | `/stencils` | Save a stencil | Bearer JWT |
| `DELETE` | `/stencils/{id}` | Delete a saved stencil | Bearer JWT |
| `GET` | `/whiteboard/state?roomCode={code}` | Fetch authoritative canvas state snapshot from database | Bearer JWT |

### WebSocket (STOMP) Destinations

| Type | Destination | Description |
|---|---|---|
| **Handshake** | `/ws` | STOMP WebSocket connection endpoint |
| **Publish** | `/app/draw` | Dispatch user stroke events (`START`, `MOVE`, `END`, `CLEAR`, `UNDO`) |
| **Subscribe** | `/topic/draw/{roomCode}` | Stream real-time stroke events for the specified room |
| **Subscribe** | `/topic/room/{roomCode}` | Stream room status transitions (`PAIRED`, `NO_ROOM`) |

---

## Project Structure

```text
3P-Doodle/
├── Backend/
│   ├── src/main/java/com/_P_Doodle/Backend/
│   │   ├── Config/        # WebSocket, Redis, Security, and Jackson beans
│   │   ├── Controller/    # REST & STOMP controllers
│   │   ├── Model/         # Entities and event DTOs
│   │   ├── Repository/    # Spring Data JPA repositories
│   │   ├── Security/      # STOMP channel interceptors & security filters
│   │   └── Service/       # Authoritative state service & realtime broadcasters
│   └── src/main/resources/
│       └── application.yml
├── Frontend/
│   ├── src/
│   │   ├── components/    # Landing animations, overlays, loaders
│   │   ├── context/       # Auth context and Supabase integration
│   │   ├── lib/           # Realtime STOMP factory, API helpers, canvas types
│   │   └── pages/         # LandingPage, OptionScreen, PlaygroundPage (Canvas)
│   └── vite.config.ts
└── docs/
    └── CURRENT_FEATURES.md # In-depth technical changelog and specifications
```

---

## Getting Started

### Prerequisites

* Java 21
* Maven 3.9+
* Node.js 18+ and npm
* Supabase project (Auth and PostgreSQL)
* Optional: Redis instance (for multi-server cluster mode)

---

### 1. Backend Setup

1. Navigate to the backend directory:
   ```bash
   cd Backend
   ```

2. Configure environment variables in your environment or `.env` file:
   ```env
   DB_USERNAME=postgres.<your-supabase-tenant>
   DB_PASSWORD=your-database-password
   DB_ISSUER_URI=your-supabase-project-ref

   # Redis fan-out (application.yml defaults this to true; set false for a single local instance)
   REDIS_ENABLED=false
   REDIS_HOST=localhost
   REDIS_PORT=6379
   REDIS_PASSWORD=
   REDIS_CHANNEL=whiteboard-events
   REDIS_ROOM_CHANNEL=room-events

   # Optional: async snapshot persistence through RabbitMQ (defaults to false)
   RABBITMQ_ENABLED=false
   RABBITMQ_HOST=localhost
   RABBITMQ_PORT=5672
   RABBITMQ_USER=guest       # guest only works from localhost; use a real user in Docker
   RABBITMQ_PASSWORD=guest

   # Optional tuning (defaults shown)
   DB_POOL_SIZE=8            # shared Supabase pooler limit across ALL instances
   DB_POOL_MIN_IDLE=2
   JPA_SHOW_SQL=false
   SECURITY_LOG_LEVEL=INFO   # DEBUG for auth troubleshooting
   APP_LOG_LEVEL=INFO        # DEBUG logs every draw event
   ```

3. Run the application:
   ```bash
   mvn spring-boot:run
   ```
   The backend starts at `http://localhost:8080`.

---

### 2. Frontend Setup

1. Navigate to the frontend directory:
   ```bash
   cd Frontend
   ```

2. Create a `.env` file:
   ```env
   VITE_SUPABASE_URL=https://<your-supabase-project-ref>.supabase.co
   VITE_SUPABASE_ANON_KEY=your-supabase-anon-key
   VITE_API_URL=http://localhost:8080
   # Sketch-Engine endpoint for stencils (its ALLOWED_ORIGINS must include this site)
   VITE_SKETCH_API_URL=http://localhost:8000/sketch
   ```

3. In your Supabase Dashboard under Authentication -> URL Configuration:
   * Set Site URL to `http://localhost:5173`
   * Add `http://localhost:5173/**` and `http://localhost:5173/Home` to Redirect URLs.

4. Install dependencies and start the development server:
   ```bash
   npm install
   npm run dev
   ```
   Open `http://localhost:5173` in your browser.

---

## Testing

Run backend tests:
```bash
cd Backend
mvn test
```

Build the frontend client:
```bash
cd Frontend
npm run build
```

### Load testing

Measured with k6 (`loadtest/run-load-tests.sh all`, fully local stack, single laptop). Full tables, setup and caveats are in [`loadtest/README.md`](loadtest/README.md).

| Setup | Concurrent drawers | Draw events/s | p50 | p95 | p99 | Lost / errors |
|---|---|---|---|---|---|---|
| 1 instance | 200 | ~6.3k | 2 ms | 5 ms | 8 ms | 0 / 0 |
| 1 instance | 1000 (500 rooms) | ~30.1k | 4 ms | 39 ms | 88 ms | 0 / 0 |
| 2 instances via Redis (warm) | 200 (100 rooms) | ~6.3k | 3 ms | 10 ms | 15 ms (cross-instance) | 0 / 0 |

Latency is end to end (client send to client receive). Postgres was local, so production numbers on Supabase will differ for snapshot writes. Results vary between runs (the 1000-drawer p95 was 24 ms in one run and 39 ms in another), and the first two-instance run after a cold start had a p99 of 466 ms; see `loadtest/README.md`.

---

## License

This project is licensed under the MIT License - see the LICENSE file for details.
