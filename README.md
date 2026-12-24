# Tomato Live

Tomato Live is a Java 21 backend for restaurant orders, rider dispatch, payment callbacks, and live order tracking. It has no third-party runtime dependencies. The service includes a small HTTP router and JSON implementation.

**Live demo:** [tomatorun-tomato-live.vercel.app](https://tomatorun-tomato-live.vercel.app) — deployment is currently unavailable (the URL returned HTTP 404 when checked on Dec 24, 2026). The API should respond at `/health` and interactive route docs at `/docs` after deployment.

## Quick start

Requirements: JDK 21+, Bash, and Git. From the repository root:

```bash
cd tomato-live
cp ../.env.example .env
# Edit .env and replace the local placeholder secrets.
set -a
source .env
set +a
./scripts/run.sh
```

The server listens on `http://localhost:8080` by default. Visit `/docs` for the interactive API reference or `/openapi.json` for OpenAPI. The `.env` file is ignored by Git. On Windows, run these commands in Git Bash or WSL.

To compile and run the integration suite:

```bash
./scripts/test.sh
```

To run the evaluation simulator, start the service with `EVAL_HOOKS_ENABLED=true` and then run:

```bash
./scripts/simulate.sh --base http://localhost:8080 --orders 200 --riders 100 --duration 60
```

Docker is supported from `tomato-live/`:

```bash
docker build -t tomato-live .
docker run --rm -p 8080:8080 --env-file ../.env tomato-live
```

For a real deployment, supply unique secrets through the hosting provider and mount persistent storage at the configured `DATA_FILE` location. Do not use the example values as production secrets. The app is single-instance because its source of truth is in memory.

## Test logins

For a fresh local run using the included `.env.example`, the seeded admin login is `admin@tomato.local` / `LocalTomatoAdmin!2026`. This is a disposable local-only credential; change it before use and never configure it on a public deployment. Create customer, restaurant, or rider test accounts through `POST /api/auth/register` (request examples are on `/docs`) and then sign in with the same email/password through `POST /api/auth/login`. The response includes a JWT; send it as `Authorization: Bearer <jwt>` to protected routes. The registration example in `/docs` is illustrative; it does not create a pre-seeded account.

An admin is seeded at startup. For repeatable local access, set `ADMIN_EMAIL` and `ADMIN_PASSWORD` in `.env` before starting. If `ADMIN_PASSWORD` is omitted, the app generates a password and prints it to the startup log. Never use that generated or documented local password on a public deployment.

## Feature status

| Feature | Status |
| --- | --- |
| Customer, restaurant, rider registration and login | Implemented |
| Orders, idempotent creation, payment state and lifecycle | Implemented; payment provider is a mock |
| Background dispatch, rider offers and capacity reservation | Implemented in-process |
| Rider location updates, ETA and SSE order tracking | Implemented in-process |
| Admin metrics and delay analysis | Implemented |
| Grounded support assistant | Implemented with deterministic fallback; optional Anthropic planner requires `ANTHROPIC_API_KEY` |
| Persistence | JSON snapshot to `DATA_FILE`; single-instance and local-file based |
| Horizontal scaling / shared transactional database | Not implemented |
| Public live deployment | Not currently working; linked Vercel URL returned 404 on Dec 24, 2026 |

## API routes

The implementation registers these route paths (parameter names are preserved):

| Group | Routes |
| --- | --- |
| Health and docs | `GET /health`, `GET /api/health`, `GET /`, `GET /docs`, `GET /openapi.json` |
| Auth | `POST /api/auth/register`, `POST /api/auth/login`, `GET /api/auth/me` |
| Orders | `POST /api/orders`, `GET /api/orders`, `GET /api/orders/:id`, `POST /api/orders/:id/status`, `POST /api/orders/:id/pay`, `GET /api/orders/:id/track` |
| Riders | `POST /api/riders/:id/location`, `GET /api/riders/:id/offers`, `POST /api/riders/:id/offers/:offerId/accept`, `POST /api/riders/:id/offers/:offerId/decline`, `GET /api/riders/:id`, `GET /api/riders/:id/route` |
| Payments and support | `POST /api/payments/webhook`, `POST /api/support/ask` |
| Admin and evaluation | `GET /api/admin/metrics`, `GET /api/admin/delay-reasons`, `POST /api/eval/actors` (disabled unless evaluation hooks are enabled) |

The support tools are named exactly `get_latest_order`, `get_order_status`, `get_rider_location`, `get_eta`, and `analyze_delay`. All support tools scope order access to the caller.

Orders follow `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`; cancellation is available subject to role and current state. `POST /api/orders` requires an `Idempotency-Key`. See [ARCHITECTURE.md](ARCHITECTURE.md) for the data model, request flow, and trade-offs.

## Configuration

See [`.env.example`](.env.example) for local settings. Key variables:

| Variable | Default | Purpose |
| --- | --- | --- |
| `PORT` | `8080` | HTTP listen port |
| `JWT_SECRET` | generated at startup | Stable signing key for tokens that must survive restart |
| `DATA_FILE` | `data/tomato-live.json` | Snapshot path; persistent volume required in hosting |
| `WEBHOOK_SECRET` | test-only fallback in code; set explicitly for hosting | HMAC secret used to verify payment webhooks; Render generates one |
| `ADMIN_EMAIL` | `admin@tomato.local` | Seeded admin email |
| `ADMIN_PASSWORD` | generated at startup | Set locally or in hosting secrets to control admin login |
| `EVAL_HOOKS_ENABLED` | `false` | Enables `POST /api/eval/actors`; keep disabled for a public production deployment |
| `ANTHROPIC_API_KEY` | unset | Enables the optional Anthropic support planner |
| `LLM_MODEL` | `claude-sonnet-5-5` | Model name sent to Anthropic when the planner is enabled |

Additional dispatch, rate limit, webhook, and retention settings are in `tomato-live/src/main/java/com/tomato/Config.java`.

## AI usage log

- The support feature can optionally call Anthropic Messages API when `ANTHROPIC_API_KEY` is configured. It can select only the five named support tools above; the deterministic support flow remains available without the key.
- During the Dec 24, 2026 documentation and qualification pass, OpenAI Codex inspected the repository and drafted these README and architecture documentation updates. It did not generate or change application code in this pass.
- Earlier AI assistance used to create the existing application code is not documented in the repository, so this log does not claim a complete history of that work.

## Deployment

The included [Render Blueprint](render.yaml) builds and runs the Java service from `tomato-live/`. To create it, push this repository to GitHub, open Render **New → Blueprint**, connect this repository, and deploy the root `render.yaml` on the `main` branch. Render must have GitHub access to the repository.

The blueprint sets `autoDeployTrigger: checksPass`. After the first deploy, pushes to `main` run the GitHub Actions integration suite in `tomato-live/`; Render deploys the commit after its CI checks pass. Check Render **Settings → Auto-Deploy** if the service was created before this setting was added. Changes only deploy after they are committed and pushed; local unpushed edits are not sent to Render.

The service exposes `/health` and the generated root URL serves `/docs`. Render generates `JWT_SECRET`, `WEBHOOK_SECRET`, and `ADMIN_PASSWORD`. Copy the generated admin email/password from the Render environment settings when you need to sign in; do not put them in this README. The API stores data in a local JSON snapshot, so configure a persistent disk mounted at `/app/data` if data must survive instance replacement. Keep this service at one instance until its in-memory store is replaced with shared persistence and coordination. The current Vercel link is not a working deployment.

## License

No license file is included yet.
