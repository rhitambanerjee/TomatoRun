# Tomato Live - order dispatch & live tracking backend

One deployable Java 21 service, **zero third-party dependencies** (JDK only), split into clear modules:

| Module (`com.tomato.*`) | Responsibility |
|---|---|
| `http`, `api` | HTTP server (virtual threads), routing, auth/role gate, **one error format**, rate limiting, route handlers |
| `auth` | JWT (HS256) + PBKDF2 passwords, roles: customer / restaurant / rider / admin |
| `order` | Order API, **state machine**, **idempotency** |
| `dispatch` | **Async dispatch worker** (queue-driven), offers, 30 s expiry, race-safe accept |
| `rider`, `geo` | Location ingestion (grid spatial index), offline detection |
| `tracking` | Realtime gateway (**SSE**), ETA |
| `payment` | Signed webhook receiver + mock payment provider |
| `support` | AI support agent (tool calls, grounded) + delay classifier |
| `docs` | OpenAPI document and `/docs` page generated from the live route table |

```
 customer ──POST /api/orders (Idempotency-Key)──▶ Order API ──▶ store
 restaurant ──POST /status READY──▶ OrderService ──enqueue(orderId)──▶ [dispatch queue] ──▶ worker threads
                                                                              │  nearest online rider in radius, capacity-reserving OFFER
 rider ──POST /location (5 s)──▶ grid index ◀── nearest query ───────────────┘  30 s TTL ─▶ next rider
 rider ──POST /offers/:id/accept──▶ atomic assign (order.lock → rider.lock)
 PSP ──POST /api/payments/webhook (HMAC)──▶ PAID ──▶ ACCEPTED
 customer ◀──SSE /api/orders/:id/track── TrackingHub ◀── status changes + rider pings (ETA recomputed)
```

## Run locally

Needs only a JDK 21+ (`java -version`). Copy `.env.example` to `.env` (gitignored; the Java app reads it from the folder it is started in; real environment variables win).

| | macOS / Linux / Git Bash | Windows PowerShell |
|---|---|---|
| start server (terminal 1, leave running) | `./scripts/run.sh` | `.\scripts\run.ps1` |
| guided happy-path demo (terminal 2) | `./scripts/demo.sh` | `.\scripts\demo.ps1` |
| 200 orders / 100 moving riders | `./scripts/simulate.sh --duration 60` | `.\scripts\simulate.ps1 --duration 60` |
| 39 integration tests (~2.5 min, includes 70 s of real-time waits) | `./scripts/test.sh` | `.\scripts\test.ps1` |

If PowerShell blocks scripts: `powershell -ExecutionPolicy Bypass -File .\scripts\run.ps1`.
Docs: <http://localhost:8080/docs>. Docker: `docker build -t tomato-live . && docker run -p 8080:8080 --env-file .env tomato-live`.

### Configuration (env)

| Variable | Default | Meaning |
|---|---|---|
| `PORT` | 8080 | listen port |
| `EVAL_HOOKS_ENABLED` | false | enables `POST /api/eval/actors` (aliases `EVAL_ENABLED`, `ENABLE_EVAL_HOOKS`) |
| `WEBHOOK_SECRET` | random per boot | HMAC secret for the payment webhook. Set `whsec_aiopen_r2_test` for local testing and for the evaluation window only |
| `JWT_SECRET` | random per boot | set it for stable tokens across restarts |
| `ADMIN_EMAIL` / `ADMIN_PASSWORD` | `admin@tomato.local` / random (logged at boot) | seeded admin |
| `OFFER_TTL_SECONDS` | 30 | offer lifetime before moving to the next rider |
| `RIDER_OFFLINE_AFTER_SECONDS` | 60 | silence before a rider is offline |
| `DISPATCH_RADIUS_KM` / `DISPATCH_MAX_RADIUS_KM` | 5 / 12 | base and cap (radius widens while an order waits or under surge) |
| `DEFAULT_RIDER_CAPACITY` | 2 | capacity when not specified |
| `PAYMENT_WEBHOOK_URL` | unset | if set, the mock provider POSTs the signed webhook here over HTTP (else in-process, same code path) |
| `GEMINI_API_KEY` (or `GOOGLE_API_KEY`) | unset | turns on LLM mode for support using Gemini; model defaults to `gemini-3.6-flash` (override with `LLM_MODEL`) |
| `ANTHROPIC_API_KEY` | unset | alternative provider (used only if no Gemini key; force with `LLM_PROVIDER`) |
| `.env` file | - | read by the Java app itself from the working directory (gitignored; real env vars win); see `.env.example` |
| `RATE_LIMIT_ENABLED`, `RL_*` | on, generous | token-bucket limits |

## API (also at `/docs`, `/openapi.json`)

All protected routes take `Authorization: Bearer <jwt>`. Errors always look like
`{"error": {"code", "message", "details": [], "request_id"}}` (400 validation, 401, 403, 404, 409 state/conflict, 422, 429, 500).

| Route | Who | Notes |
|---|---|---|
| `POST /api/orders` | customer | `Idempotency-Key` required. Body: `restaurant_id`, optional `items[{name,quantity,price}]`, optional `delivery_location{lat,lng}` (defaults to the customer's saved location). Returns `id,status,total,...` |
| `GET /api/orders/:id` | owner customer, restaurant, assigned rider, admin | status, total, payment, rider + live location, `eta_seconds`, history |
| `POST /api/orders/:id/status` | role-dependent | `{"status":"READY"}` etc. |
| `POST /api/orders/:id/pay` | customer | mock provider: sends a signed webhook to us after a short delay |
| `GET /api/orders/:id/track` | participants | **SSE** (below). Browsers may use `?access_token=<jwt>` |
| `POST /api/riders/:id/location` | that rider | `{"lat","lng"}` every ~5 s |
| `GET /api/riders/:id/offers` | that rider | `{"offers":[{"offer_id","order_id",...}]}` (pending only) |
| `POST /api/riders/:id/offers/:offerId/accept` | that rider | 200 / 409 expired-or-taken-or-capacity / 404 not yours |
| `POST /api/riders/:id/offers/:offerId/decline` | that rider | moves on immediately |
| `GET /api/riders/:id`, `/route` | rider/admin | state; planned stop order for batched orders |
| `POST /api/payments/webhook` | provider | HMAC-signed |
| `POST /api/support/ask` | customer/admin | `{"question","order_id?"}` |
| `GET /api/admin/metrics`, `/delay-reasons` | admin | dispatch latency, surge, delay classification |
| `POST /api/eval/actors` | - | test hook, exactly as specified |
| `POST /api/auth/register`, `/login`, `GET /me` | - | normal accounts |

### Order state machine (M2)

`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, plus `CANCELLED` from PLACED/ACCEPTED/READY.
Anything else → `409 ILLEGAL_TRANSITION`. Who: restaurant sets ACCEPTED/READY, the **assigned** rider sets PICKED_UP/DELIVERED,
customer may cancel only before READY, restaurant/admin may cancel through READY (a paid cancelled order gets `refund_status=REFUND_PENDING`).
Repeating the current status is a harmless no-op (200). `ACCEPTED` is refused with `409 PAYMENT_REQUIRED` until payment succeeded; a successful
payment webhook moves a PLACED order to ACCEPTED automatically (so "accept after payment" holds whichever side acts first).

### Idempotent create

Same `Idempotency-Key` + same body → the original response (status 201, header `Idempotent-Replayed: true`). Concurrent duplicates block on one
in-flight future, so 50 parallel requests create exactly one order. Same key + different body → `422 IDEMPOTENCY_KEY_REUSED`.
Keys are scoped per customer. Totals: server-computed from item prices when all items have one; otherwise `total`/`amount` if supplied; otherwise a flat default price per item.

### Dispatch (M4): how the invariants are guaranteed

* HTTP never dispatches. `READY` only enqueues the order id; worker threads (`DISPATCH_WORKERS`) do the matching. A 1 s tick re-queues orders still waiting (oldest first) and capacity release wakes them immediately.
* Candidates = online riders in the radius from the **grid index**, nearest first (ties: lighter load). Radius widens the longer an order waits and under surge.
* An **offer reserves a capacity slot** on the rider (`assigned + pending ≤ capacity`), so a rider is never offered more than it can carry.
* An order has **at most one active offer**; accept only succeeds for that offer. Accept, expiry, decline, cancel and delivery all run under `order.lock → rider.lock` (single global lock order → no deadlock, no check-then-act outside a lock).
* Offer expires at exactly 30 s (timer) → slot released → next-nearest rider not yet offered this order. If everyone nearby already saw it, a new round starts.
* Riders silent for 60 s are taken out of matching and their open offers move on at once; a ping brings them back.
* Verified by `TestMain`: 30 riders racing one order (one winner), capacity-2 rider with 8 ready orders accepting in parallel (≤ 2), 40 riders × 120 orders with parallel accept/deliver (0 double assignments, load reaches but never exceeds 2), and the simulator. The exact rubric load (300 orders over 120 s, 100 moving riders pinging every 5 s) delivered 300/300 with 0 double assignments, max load 2, READY→assigned p95 ≈ 4.9 s (dominated by the simulated riders' 5 s poll), no 429/5xx. A real-time test also confirms the 30 s offer TTL (next rider offered at 30.5 s) and the 60 s offline rule.

### Rider locations (M3)

`POST /location` is O(1): validate, update the rider's volatile state + smoothed speed, move it between ~1.1 km grid cells only when it crosses a border. Nearest-rider queries scan only the cells overlapping the radius. It is the same idea as Redis GEO / geohash buckets without a network hop.

### Live tracking & ETA (M5)

`GET /api/orders/:id/track` is `text/event-stream`. Frames: `id: n` + `data: {json}`; `json.type` is `snapshot` (first), `status`, `rider_assigned`, `location`. Every frame carries
`status, payment_status, eta_seconds, eta_minutes, eta_at, phase, rider{id,lat,lng,speed_kmh,online}, location{lat,lng}, dropoff`. A `: keepalive` comment is sent every 15 s; the stream closes after DELIVERED/CANCELLED.
Each client has a bounded queue drained by its own virtual thread, so a slow client can never delay rider pings.
ETA = remaining legs (rider→restaurant→customer, or rider→customer after pickup) at the rider's **live smoothed speed** (clamped 10-40 km/h) with a 1.3 road factor; before assignment it uses prep/dispatch allowances. It is recomputed on every ping.

### Payments (M6)

`X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`, verified over the raw bytes in constant time. Missing/forged/tampered → `401 INVALID_SIGNATURE`;
timestamp more than 5 min off → `401 SIGNATURE_EXPIRED` (replay of old captures). Event ids are remembered: re-delivery → `200 {"duplicate": true}`, applied once; a PAID order can never be paid twice. `amount < total` → `422 AMOUNT_MISMATCH`.

### AI support (M7)

`POST /api/support/ask {"question": "Where is my order?"}` (order inferred from the text, `order_id`, or the customer's latest order). The agent can only learn about an order through tools
(`get_order_status`, `get_rider_location`, `get_eta`, `analyze_delay`, `get_latest_order`), each scoped to the caller; the response includes the full `tool_calls` trace and, for lateness, a `delay_analysis`.
Unknown or foreign order ids → "I couldn't find…", never a guessed status. Default mode is a deterministic tool-calling agent. With `GEMINI_API_KEY` set (Gemini function calling; or `ANTHROPIC_API_KEY`), an LLM drives the same tools and its text is discarded
(falling back to the deterministic answer) if it names an order status no tool returned.
Delay classification (also `GET /api/admin/delay-reasons`) ranks per-stage SLA overruns: `PAYMENT_PENDING, RESTAURANT_PREP_DELAY, NO_RIDER_AVAILABLE, RIDER_NOT_RESPONDING, RIDER_SLOW_TO_PICKUP, RIDER_OFFLINE, LONG_DELIVERY_TIME`.

### Bonus
* Rate limiting: token buckets per user/IP, `429` + `Retry-After`; generous defaults, strict on auth.
* Surge-aware assignment: surge ratio = waiting orders / free rider slots; widens the radius and prefers batching.
* Batching: under surge, prefers a rider already collecting an order whose pickup is ≤ 1 km and drop-off ≤ 4 km away; `batched_with` on the order; `GET /api/riders/:id/route` plans one route with pickups before drop-offs.

## Deploying for the evaluation (security checklist)

The evaluation needs two things that are unsafe in a real deployment, so they are off by default and set in the host dashboard (never committed):

1. `EVAL_HOOKS_ENABLED=true`: `POST /api/eval/actors` is unauthenticated by design (it hands out rider/restaurant/customer tokens; it cannot create admins). **Turn it off after evaluation.**
2. `WEBHOOK_SECRET=whsec_aiopen_r2_test`: required so the evaluators can sign events, but it is public, so anyone can forge payment webhooks while it is set. **Rotate to a random value after evaluation** (the mock provider keeps working, it uses the same secret).

Also set `JWT_SECRET` and `ADMIN_PASSWORD` (the blueprint generates them). The server logs a warning at boot when either risky setting is active.

### Render environment variables

| Variable | Value | When |
|---|---|---|
| `EVAL_HOOKS_ENABLED` | `true` | evaluation window only |
| `WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | evaluation window only (then a random value) |
| `JWT_SECRET`, `ADMIN_PASSWORD` | auto-generated by `render.yaml` | always |
| `GEMINI_API_KEY` | your key (optional) | enables the Gemini support agent; without it support runs in rules mode |
| `PORT` | set by Render automatically | - |

Use an always-on instance for the evaluation: a free instance that spins down loses all in-memory state and has a cold start.

## Honest limitations / production path

* **State is in memory on a single node** (the build environment had no access to Maven Central, so no Postgres/Redis drivers). 50 k orders/day is only ~0.6 orders/s average and roughly 10–20/s at peak, which one JVM handles comfortably, but a restart loses state. Store access is isolated in `Store`; the production swap is Postgres (orders, offers; `SELECT … FOR UPDATE` replaces `order.lock`), Redis GEO for locations, a durable queue (SQS/Redis streams) for dispatch, and Redis pub/sub to fan SSE out across instances.
* Terminal orders are evicted after `RETENTION_HOURS` (48) to bound memory.
* The LLM mode of support is tested against a local stub that speaks Gemini's wire format, but it has not been run against the real Google API (no key in the sandbox); the deterministic mode is the default and is fully tested. The Dockerfile was not built here (no Docker in the sandbox); it runs the same `javac` command as `scripts/build.sh`.
* The order body shape was not specified in the brief; field names are accepted liberally (`restaurant_id`/`restaurantId`, `delivery_location`/`dropoff`/…, `items[].qty`). If items carry no price a flat default (100) is used.
