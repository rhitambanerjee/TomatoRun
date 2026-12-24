# Tomato Live Architecture

## Purpose

Tomato Live is a single-process Java 21 HTTP service for restaurant orders, rider dispatch, payment callbacks, live tracking, and delivery support. It uses only the JDK and the project's small JSON implementation; it has no runtime database or framework dependency.

## Runtime and module map

`Main` loads environment configuration and starts `App`. `App` is the composition root: it creates the services, connects them to the shared `Store`, registers routes, starts dispatch and maintenance workers, then starts the HTTP server.

```mermaid
flowchart LR
    Client[Customer, restaurant, rider, admin] --> HTTP[HTTP server and router]
    HTTP --> API[API route handlers]
    API --> Auth[Auth service and JWT]
    API --> Orders[Order service and idempotency]
    API --> Riders[Rider service]
    API --> Payments[Payment service]
    API --> Support[Support tools and delay analysis]
    Orders --> Dispatch[Async dispatch workers]
    Riders --> Geo[In-memory grid location index]
    Dispatch --> Geo
    Orders --> Tracking[Tracking hub and ETA]
    Riders --> Tracking
    Dispatch --> Tracking
    Auth --> Store[(Concurrent in-memory Store)]
    Orders --> Store
    Riders --> Store
    Dispatch --> Store
    Payments --> Store
    Support --> Store
    Store <--> Snapshot[Atomic JSON snapshot file]
```

| Package | Responsibility |
| --- | --- |
| `http`, `api` | JDK HTTP server, route matching, body parsing, authentication gates, CORS, rate limiting, and a consistent error response. |
| `auth` | Account registration/login, PBKDF2 password hashes, role claims, and HS256 JWT signing/verification. |
| `domain` | Account, order, rider, offer, payment, and status types. |
| `store` | Shared concurrent in-memory maps and the JSON snapshot persistence adapter. |
| `order` | Order creation, idempotency, authorization, state transitions, payment application, and retention. |
| `dispatch` | Asynchronous ready-order queue, rider matching, offer lifecycle, expiry, and capacity reservation. |
| `rider`, `geo` | Rider location ingestion, online/offline handling, and grid-based nearby lookup. |
| `tracking` | Server-Sent Events (SSE) subscriptions and ETA calculation. |
| `payment` | Mock payment provider plus signed webhook verification and processing. |
| `support` | Tool-scoped order support, optional LLM planner, deterministic fallback, and delay classification. |
| `docs` | OpenAPI JSON and the `/docs` page generated from registered routes. |
| `sim` | Load and workflow simulator for an enabled evaluation environment. |

## Request and security path

The HTTP server runs handlers on virtual threads. It reads and bounds request bodies, resolves a route, checks bearer JWTs and route roles, applies rate limits, calls the handler, and returns JSON or an SSE stream. API errors use the common `{ error: { code, message, details, request_id } }` shape.

Customer, restaurant, and rider accounts are registered through the API; admin is seeded at startup. Passwords are stored as PBKDF2 hashes. JWTs use `JWT_SECRET`; when it is omitted, a random secret is generated at boot, so tokens do not remain valid across restarts. Set a stable secret for a deployed service.

## Order and payment flow

1. A customer posts an order with an `Idempotency-Key`. The service fingerprints the canonical request body and scopes the key to that customer. Same-key/same-body retries replay the original response; different bodies return `422`.
2. New orders start in `PLACED`. The allowed path is `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`; cancellation is allowed from `PLACED`, `ACCEPTED`, and `READY` subject to role rules.
3. `ACCEPTED` requires `payment_status=PAID`. The mock provider sends a signed webhook. The service checks an HMAC-SHA256 signature and timestamp before applying a payment event. Applying payment to an order is idempotent at the order level.
4. When the restaurant moves an order to `READY`, the order ID is placed on a dispatch queue. The HTTP handler does not perform rider matching itself.

## Dispatch and concurrency

Dispatch workers select online riders from the grid cells overlapping the configured radius, then recheck exact distance and rank nearby candidates. Radius can widen with wait time and surge. Each offer expires after the configured TTL (30 seconds by default); expiry or decline releases its reservation and allows the next candidate to be tried.

The concurrency invariant is **order lock, then rider lock**. Offer creation reserves one rider capacity slot, and an order stores only one active offer ID. Accept, expiry, decline, cancellation, and delivery coordinate through these locks. This prevents two riders from accepting the same order and prevents assignments/offers from exceeding rider capacity.

## Rider locations and tracking

Rider pings update volatile in-memory coordinates, speed estimate, last-seen time, and the grid index. The index uses approximately 0.01-degree cells; nearby searches visit only cells intersecting the query radius and then check exact distance. A maintenance sweep removes riders from the live matching index after 60 seconds without a ping.

Customers and other authorized participants subscribe to `GET /api/orders/:id/track`. The server sends an initial snapshot and then status, assignment, or location events over SSE. Rider pings trigger location events for active orders. ETA uses current order phase, rider location, smoothed speed, and the configured road factor. Subscriber queues are bounded so a slow client cannot block location updates for other clients.

## Support and operations

`POST /api/support/ask` builds a tool interface scoped to the caller. The deterministic support path uses order status, rider location, ETA, and delay-analysis tools; responses include the tool-call trace. If `ANTHROPIC_API_KEY` is configured, an LLM can select the same tools and draft text. Ungrounded status claims are rejected and fall back to deterministic wording. Admin routes expose aggregate metrics and delay reasons.

## Persistence and restart behavior

The runtime source of truth is the in-memory `Store`. `Persistence` writes a versioned JSON checkpoint to `DATA_FILE` (default `data/tomato-live.json`) once per second and during graceful shutdown. It writes a temporary sibling file and atomically replaces the snapshot when supported. The snapshot contains accounts, orders and status history, rider capacity and last-known location, and completed order idempotency responses.

On startup the snapshot is loaded before services start. Customer and restaurant order indexes and rider assigned-order sets are rebuilt. Riders start offline because a process restart invalidates their heartbeat lease. Pending dispatch offers are not restored; ready orders without a rider are queued again. SSE subscribers, rate-limit buckets, metrics samples, and payment webhook event-ID cache are process-local.

This design is single-instance. For hosted use, `DATA_FILE` must point inside a persistent mounted volume; an ephemeral container filesystem will still lose the snapshot on replacement. A shared volume is not a substitute for a multi-instance transactional database. To scale horizontally or require stronger transaction/durability guarantees, replace the file adapter and in-memory store with a database-backed repository (for example Postgres), and use shared location/queue/pub-sub services as needed.

## Route groups

| Group | Routes |
| --- | --- |
| Health and docs | `GET /health`, `GET /api/health`, `GET /`, `GET /docs`, `GET /openapi.json` |
| Auth | `POST /api/auth/register`, `POST /api/auth/login`, `GET /api/auth/me` |
| Orders | `POST /api/orders`, `GET /api/orders`, `GET /api/orders/:id`, `POST /api/orders/:id/status`, `POST /api/orders/:id/pay`, `GET /api/orders/:id/track` |
| Riders | `POST /api/riders/:id/location`, `GET /api/riders/:id/offers`, `POST /api/riders/:id/offers/:offerId/accept`, `POST /api/riders/:id/offers/:offerId/decline`, `GET /api/riders/:id`, `GET /api/riders/:id/route` |
| Payments and support | `POST /api/payments/webhook`, `POST /api/support/ask` |
| Admin and evaluation | `GET /api/admin/metrics`, `GET /api/admin/delay-reasons`, `POST /api/eval/actors` (disabled unless eval hooks are enabled) |

## Data model

The `Store` holds these in-memory records. IDs are generated by the application and related records refer to one another by ID.

| Record | Important fields / relationships |
| --- | --- |
| `Account` | ID, role, name, normalized email, password hash, and optional coordinates. Roles are customer, restaurant, rider, or admin. |
| `Order` | Customer and restaurant IDs, pickup/drop coordinates, item/total data, status, payment status, timestamps, status history, optional rider ID, and active offer ID. |
| `Rider` | Account ID, capacity, assigned order IDs, online/heartbeat state, coordinates, and speed estimate. |
| `Offer` | Offer ID, order ID, rider ID, lifecycle timestamps/state, and the rider capacity reservation it represents. |
| Idempotency entry | Customer-scoped key, request fingerprint, and saved response for safe order-create retries. Persisted completed entries are restored from the snapshot. |
| Payment event | Verified webhook event ID and order/payment result. The duplicate-event cache is process-local. |

The JSON snapshot stores accounts, orders/history, rider capacity and last-known location, and completed idempotency responses. Volatile dispatch offers, current SSE subscribers, rate limit state, metrics samples, and payment event IDs are not durable.

## Trade-offs and limits

- **Single process:** in-memory locks and maps keep the implementation small and make order/rider coordination direct. Multiple replicas would have independent state and could make conflicting assignments. Use one instance until the repository layer and coordination services are replaced with shared transactional infrastructure.
- **Snapshot persistence:** atomic JSON replacement is dependency-free and easy to inspect, but it is not a database transaction log. A crash between checkpoints can lose recent changes; a container without a persistent mounted path loses the snapshot on replacement.
- **In-process dispatch and tracking:** background workers and SSE avoid extra queue/pub-sub services, but all work and subscribers are tied to one process. Restart drops active streams and rebuilds dispatch for ready unassigned orders.
- **Mock payments:** the built-in provider supports local end-to-end flows and webhook signature validation; it does not charge a real payment method.
- **Optional LLM:** support responses are grounded in caller-scoped tool results and fall back to deterministic text on planner errors. The API key and order questions are sent to Anthropic when enabled; deployments should review their data handling requirements.
- **Operational deployment:** this server needs a Java 21 runtime/container, externally managed secrets, HTTPS termination, and persistent storage for `DATA_FILE`. The current data model is not ready for horizontal scaling.

## Configuration and local commands

Configuration is read from environment variables in `Config`. Common deployment settings include `PORT`, `JWT_SECRET`, `DATA_FILE`, `WEBHOOK_SECRET`, `OFFER_TTL_SECONDS`, `RIDER_OFFLINE_AFTER_SECONDS`, and `EVAL_HOOKS_ENABLED`.

```bash
./scripts/build.sh
./scripts/run.sh
./scripts/test.sh
```

The service requires Java 21 or newer. The test script compiles both main and test sources and runs the integration tests against real ephemeral HTTP ports.
