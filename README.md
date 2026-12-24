# Tomato Live

A Java 21 backend for restaurant orders, rider dispatch, payments, and live order tracking. It uses the JDK and a small in-project JSON parser; there are no third-party runtime dependencies.

## Run locally

```bash
./scripts/run.sh
./scripts/test.sh
```

The service listens on port 8080 by default. The route list and request examples are available at `/docs`; the generated OpenAPI document is at `/openapi.json`.

To try the load simulator, start the service with `EVAL_HOOKS_ENABLED=true`, then run:

```bash
./scripts/simulate.sh --base http://localhost:8080 --orders 200 --riders 100 --duration 60
```

Docker is also supported:

```bash
docker build -t tomato-live .
docker run -p 8080:8080 -e EVAL_HOOKS_ENABLED=true tomato-live
```

## How it is put together

`App` wires the HTTP server, route handlers, and services. Orders move through a small state machine. When a restaurant marks an order ready, the order ID goes to a background dispatch queue; workers offer it to nearby online riders. Offers reserve rider capacity, and assignment operations take the order lock before the rider lock.

Rider locations are kept in an in-memory grid for nearby searches. Customers and other participants can follow an order over server-sent events. The support endpoint uses order-scoped tools, with an optional LLM planner when `ANTHROPIC_API_KEY` is set.

The store is in memory and periodically writes a JSON snapshot to `DATA_FILE` (default `data/tomato-live.json`). This supports a single instance; it is not a shared database for multiple replicas. See [architecture.md](architecture.md) for request flow, restart behavior, and the main concurrency rules.

## Configuration

| Variable | Default | Notes |
| --- | --- | --- |
| `PORT` | `8080` | HTTP listen port |
| `JWT_SECRET` | random at startup | Set a stable value if tokens must survive restarts |
| `DATA_FILE` | `data/tomato-live.json` | Snapshot path; use persistent storage when hosting |
| `WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | HMAC secret for payment callbacks |
| `EVAL_HOOKS_ENABLED` | `false` | Enables the evaluation actor-creation endpoint |
| `OFFER_TTL_SECONDS` | `30` | Rider offer lifetime |
| `RIDER_OFFLINE_AFTER_SECONDS` | `60` | Time without a ping before a rider is considered offline |
| `ANTHROPIC_API_KEY` | unset | Enables the optional support planner |

Other dispatch, rate-limit, and support settings are read in `Config.java`.

## API notes

Protected routes use `Authorization: Bearer <jwt>`. Orders require an `Idempotency-Key` on creation. The main workflow is:

```text
PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED
```

Payment must succeed before an order can be accepted. Customers can cancel before preparation; restaurants and admins can cancel through `READY`. The API returns a `409` for an invalid state change.

The `/docs` page is the best place to check current route bodies and responses. It is built from the registered routes, so it stays close to the implementation.
