# CLAUDE.md - Gift Card Service

## 📋 Stack
- Spring Boot 4.1.0 + Java 21
- PostgreSQL everywhere (dev via docker-compose, test via Testcontainers, prod on Neon)
- JWT authentication (JJWT)
- JPA with Lombok
- Swagger/OpenAPI
- Mail (password reset and email verification): `EmailSender` interface with two implementations selected by profile - `SmtpEmailSender` (`spring-boot-starter-mail`/`JavaMailSender`, Brevo SMTP relay) in dev/test, `BrevoApiEmailSender` (Brevo's HTTP transactional email API) in prod, since Render blocks outbound SMTP ports; MailHog (Testcontainers) captures what `SmtpEmailSender` sends in tests

## ⚙️ Commands
```bash
docker-compose up -d postgres-dev    # Start local PostgreSQL for dev mode
.\scripts\generate-dev-cert.ps1      # One-time (or after cert expiry): generate the dev HTTPS keystore (see Dev HTTPS)
mvn clean install                    # Full build with tests
mvn spring-boot:run "-Dspring-boot.run.arguments=--spring.profiles.active=dev"  # Dev mode (served over HTTPS, see Dev HTTPS)
.\scripts\reset-dev.ps1              # Wipe the dev DB and reload the demo dataset (see Dev data seeding)
mvn test                             # Run unit tests (Mockito-based, no DB, no Docker)
mvn test -P verify                   # Run all tests + coverage gate, with real PostgreSQL 17 via Testcontainers (requires Docker)
```

### Dev HTTPS
The dev profile serves the API over HTTPS on `localhost:8080` using a locally-trusted certificate from [mkcert](https://github.com/FiloSottile/mkcert) (`scripts/generate-dev-cert.ps1`, keystore written to `certs/`, gitignored - regenerate per machine, don't commit it). One-time prerequisite: `scoop bucket add extras; scoop install mkcert`.

This exists purely to unblock the **planned** migration of the refresh token from the `AuthResponse` JSON body to an `HttpOnly` cookie: a cookie sent with `Secure` is silently dropped by the browser over plain HTTP, and `SameSite=None` (required for the front/back cross-origin setup - see CORS below) forces `Secure` on every modern browser. Without real HTTPS in dev, that migration can only be tested after deploying (Render already serves HTTPS on both services) - this makes the local dev loop possible. As of now this is **infra-only**: the app sets the cookie on login and refresh but never reads it, `app.cors.allowed-origins` for dev simply moved from `http://localhost:4200` to `https://localhost:4200`, so the Angular dev server needs to run with `ng serve --ssl` using a leaf certificate from the same mkcert local CA (`mkcert -CAROOT` to locate it) - that config lives in the front-end's own repo.

A plain self-signed cert (`keytool -genkeypair`) was deliberately not used: it's only accepted by a browser for a page visited directly (click-through warning), not for a cross-origin `fetch()`/XHR call, which just fails with a TLS error and no way to click past it - defeating the point of testing the real cross-origin cookie flow locally. A same-origin reverse proxy (front and back under one origin in dev) was also considered and rejected: prod is genuinely cross-origin (front and back are two separate Render services), so a same-origin dev setup would hide the exact cross-site cookie behavior (`SameSite=None`) this is meant to validate before deploying.

## 🧪 Testing Strategy

Two Maven profiles for different workflows:

**Unit Tests (default)** - `mvn test`
- 303 unit tests, pure Mockito (no database at all)
- Fast (~30s), no external dependencies
- Best for: Local TDD, quick feedback loops
- No Docker required

**Verify (unit + integration + coverage gate)** - `mvn test -P verify`
- 303 unit tests + 253 integration tests with real PostgreSQL 17
- Validates Flyway migrations
- Matches production database (Neon PostgreSQL 18.4)
- Runs the JaCoCo coverage gate (see "Code Coverage" below)
- Requires: Docker installed and running
- Best for: CI/CD pipelines, pre-deployment verification

**Integration test cleanup order**: Testcontainers shares one Postgres container across the whole integration suite, so every `@BeforeEach setUp()` that wipes its own tables must delete children before parents - `gift_card`, `idempotency_key`, `refresh_token` and `user` all have a FK to `merchants`, so `merchantRepository.deleteAll()` fails with a FK violation if any of those still has rows (typically `idempotency_key`, since redeem/refund/credit tests create it via the `Idempotency-Key` header). This is easy to get wrong silently: it only breaks when some other test class that leaves rows behind happens to run before yours - already missed once in `GiftCardListIntegrationTest`. Copy the cleanup order from `GiftCardServiceIntegrationTest.setUp()` for any new integration test that touches merchants.

## 🗺️ Database Schema Diagram
An up-to-date ER diagram is generated automatically by `.github/workflows/schema-diagram.yml` whenever a push to `develop` or `main` touches `src/main/resources/db/migration/**`. It spins up Postgres, applies Flyway migrations via the `flyway-maven-plugin` (see `pom.xml`), runs SchemaSpy against it, and publishes the result to GitHub Pages: https://bbesaut.github.io/giftCardMicroService/schema/

**One-time setup required**: enable GitHub Pages for this repo (Settings → Pages → source: `gh-pages` branch) — the workflow creates/updates that branch but Pages must be turned on manually once.

## 📊 Code Coverage
`mvn test -P verify` generates a JaCoCo line/branch coverage report at `target/site/jacoco/index.html` (requires Docker). `jacoco:check` fails the build if `com.finovago.p2p.service` (the business logic) drops below 80% line/branch coverage — scoped to the `verify` profile only, so the fast unit-only feedback loop isn't penalized for logic that's only exercised by integration tests.

Two ways to see it without running Maven yourself:
- **Every PR**: `.github/workflows/ci.yml` posts a per-package coverage table to the job summary and uploads the full HTML report as a downloadable artifact.
- **Always current for `develop`/`main`**: `.github/workflows/coverage-report.yml` runs on every push to those branches and publishes the HTML report to GitHub Pages: https://bbesaut.github.io/giftCardMicroService/coverage/ (same one-time Pages setup as the schema diagram above; `keep_files: true` so the two publishers don't clobber each other's `gh-pages` content).

## 🏗️ Architecture Summary
- **Multi-tenancy**: every gift card belongs to exactly one `Merchant`. `ADMIN` is the platform owner (manages merchants, sees all cards via `/list`); `MERCHANT` is a merchant account, scoped to its own cards only. Tenant scoping is derived server-side from the JWT/API key (`merchantId` claim), never from client input.
- **Merchant users**: a `Merchant` has N `User`s (all role MERCHANT, all human), distinguished by an `owner` flag (can manage the merchant's other users: create via `POST /auth/me/users`, activate/deactivate via `POST /auth/me/users/{userId}/(de)activate`). `/register` creates exactly one owner per new merchant — `owner` is never client-settable outside `/register`, so no endpoint can create a second one. Every other user is added via the owner's self-service routes — there is no admin-side equivalent. Deactivated users are blocked at login/refresh and their refresh tokens are revoked, but an access token already issued before deactivation stays valid until its own ~15 min expiry (stateless JWT, no per-request DB check by design).
- **Merchant lifecycle (ADMIN-side)**: an ADMIN lists every merchant and can activate/deactivate one via `POST /admin/merchants/{id}/(de)activate`, and override its rate limit via `POST /admin/merchants/{id}/rate-limit-capacity` (see `MerchantService`). Deactivating a merchant is enforced in three separate places — easy to miss one if `Merchant` gains a new consumer later: `AuthService.login`/`.refresh` reject when `user.getMerchant().isActive()` is false, and `ApiKeyService.resolve` rejects when the key's merchant is inactive. It also revokes every one of the merchant's users' active refresh tokens, but does **not** touch each `User.active` individually (`GET /admin/merchants/{id}/users`, or the merchant's own `GET /me/users`, still shows every employee as `active: true`) — that's deliberate, so reactivating the merchant doesn't silently un-deactivate an employee who was already disabled by their owner beforehand. Same stateless-JWT trade-off as user deactivation (already-issued access token stays valid until its own ~15 min expiry), plus an already-cached API key can take up to `app.api-key-cache.ttl-minutes` to be cut off.
- **JWT auth**: JJWT-based, stateless, roles (ADMIN/MERCHANT), JWT carries a `merchantId` claim (null for ADMIN). Always a human `User` — a merchant's automated/integration access goes through an API key instead (see below), never a JWT.
- **API key auth**: a merchant's automated/backend integration authenticates with a `X-Api-Key: {keyPrefix}.{secret}` header instead of a Bearer JWT (`ApiKeyAuthenticationFilter`, wired alongside `JwtAuthenticationFilter` in `SecurityConfig`). An API key is its own identity directly on `api_keys.merchant_id` — **not** a stand-in "service account" `User` (no fake email/password to manage) — so the resulting `AuthenticatedUser` principal has `merchantId` and `role=MERCHANT` but no `userId`. Tenant scoping and rate limiting work identically either way (both key off `merchantId`); anything that needs a real human (`/credit`, `/me/users/**`, `/me/api-key` itself) naturally rejects a null `userId`. Ledger entries written by an API-key-authenticated call are attributed to `"SYSTEM"` (`LedgerEntry.actorViaApiKey`), not an email. `ApiKeyService` stores only a bcrypt hash of the secret (`api_keys.hashed_secret`) plus a non-secret `key_prefix` used for lookup; the plaintext secret is shown exactly once, at generation/rotation time, and cannot be retrieved again. `resolve()` caches the `key_prefix -> ApiKey` DB lookup in-process (Caffeine, `app.api-key-cache.ttl-minutes`, default 2 min) to avoid a `SELECT` on every API-key-authenticated request — BCrypt verification against the cached hash still runs on every call, and `generateOrRotate()`/`revoke()` invalidate the cache explicitly so a rotated/revoked key stops working immediately rather than waiting out the TTL. One key per merchant (`api_keys.merchant_id` is `UNIQUE`) — generating again rotates (invalidates the previous secret) rather than creating a second one.
- **Service layer**: GiftCardService with async redemption (CompletableFuture)
- **Observability**: Correlation IDs in MDC, Loki logging in prod
- **Async**: Custom TaskExecutor with MdcTaskDecorator for MDC propagation
- **Exception handling**: GlobalExceptionHandler with custom exceptions
- **Response timing**: ResponseTimeFilter adds `X-Response-Time` header to all responses (in milliseconds)
- **CORS**: `CorsConfig` exposes a `CorsConfigurationSource` for `/api/**`, plugged into Spring Security via `.cors(...)` in `SecurityConfig` (so preflight `OPTIONS` is answered before authorization, which has no JWT to check, and 401/403/429 responses still carry CORS headers — `RateLimitFilter` runs after the Security chain, so it never sees preflights either). Origins are an exact allowlist from `app.cors.allowed-origins` (comma-separated, env var `CORS_ALLOWED_ORIGINS`): no wildcard, no path/trailing slash, validated at startup — the app refuses to boot on a missing/blank/malformed list. `dev` defaults to `https://localhost:4200` (Angular, served via `ng serve --ssl` — see Dev HTTPS); `prod` has **no default** and sets `app.cors.require-https=true`, so an `http://` origin is also rejected at startup. `allowCredentials` is `true` so the browser sends the `refresh_token` cookie to `/auth/refresh` and `/auth/logout` (see Refresh cookie origin guard below); Bearer JWT endpoints never read cookies. Allowed methods are `GET`, `POST`, `OPTIONS` (no `PUT`/`PATCH`/`DELETE` — add them here if that changes); allowed headers `Authorization`, `Content-Type`, `Idempotency-Key`; **`X-Api-Key` is deliberately not allowed** (API keys are backend-to-backend and must never be sent from a browser). Exposed to front JS (`Access-Control-Expose-Headers`): `X-Correlation-Id`, `X-Response-Time`, `Retry-After` — browsers hide any response header not listed here, so a front can only read them because of this list. CORS is a browser-side rule, not access control — authorization stays with JWT/roles/tenant scoping. Reading the cookie server-side is a separate change, and it must keep the origin guard below.
- **Refresh cookie origin guard**: `OriginCheckFilter` (only `/api/v1/auth/refresh` and `/api/v1/auth/logout`) answers `403` `{"error":"Forbidden"}` when the `Origin` header is not in `app.cors.allowed-origins`. A request without `Origin` (curl, mobile, backend) passes. Spring's `CorsFilter` already refuses foreign origins on `/api/**` before this filter runs (plain-text 403 "Invalid CORS request"), so the guard is defense in depth: it keeps the rule explicit on these routes. **Gotcha:** any endpoint that starts reading the `refresh_token` cookie must be added to the guard's path list, or it becomes CSRF-able once `allowCredentials` is on.
- **Rate limiting**: `RateLimitFilter` caps `login`, `register`, `password-reset/request`, `password-reset/confirm`, `email-verification/confirm` and `email-verification/resend` at 10 requests/minute per client IP (the only identity available pre-auth — protects against credential stuffing / account enumeration / token guessing). `POST /me/password` is capped the same way but keyed per **user id** instead of IP (an ADMIN caller has no merchantId to key on, and it's a current-password-guessing surface like login). `lookup`/`redeem`/`reserve`/`refund`/`credit` are capped at 300 requests/minute **per merchant** (from the JWT), not per IP — these are B2B endpoints called from a merchant's own backend, so all of a merchant's end users would otherwise share one IP and throttle each other. A merchant can get a custom quota via `merchants.rate_limit_capacity` (nullable override; `NULL` falls back to the `app.rate-limit.merchant-capacity` default). In-memory buckets, per-instance only (see `app.rate-limit.*` properties). Disabled under the `test` profile.
- **Email verification**: `register` and `POST /me/users` create the account with `users.email_verified = false` and email a single-use token (`EmailVerificationService`, `EmailVerificationToken`, same hashing and single-use pattern as password reset, expiry `app.email-verification.expiration-minutes`, default 1440). `login` refuses an unverified account with `403 Email Not Verified`, checked after the password. `register` issues **no session** (no token, no cookie): the owner must verify first. Existing accounts were grandfathered as verified by migration `V33`. Resending invalidates the previous token. An expired-token sweep runs hourly (`EmailVerificationTokenCleanupScheduler`, `app.email-verification.cleanup-sweep-interval-ms`). Refresh and the other endpoints don't re-check the flag: a session can only exist for a verified account.
- **Password reset**: `PasswordResetToken` mirrors `RefreshToken`'s pattern exactly — a `UUID.randomUUID()` raw token is emailed once and never stored, only its SHA-256 hash (`password_reset_tokens.token_hash`), same-day-expiring (`app.password-reset.expiration-minutes`, default 30 min), single-use (`used` flag, not deleted, so a replay of an already-consumed token is distinguishable from garbage in logs/metrics). Requesting a new reset invalidates any still-outstanding token for that account first, so at most one valid token exists per user at a time. Email delivery goes through the `EmailSender` interface, with the implementation picked by Spring profile: `SmtpEmailSender` (`@Profile("!prod")`) wraps `JavaMailSender` against Brevo's SMTP relay in dev via `MAIL_HOST`/`MAIL_USERNAME`/`MAIL_PASSWORD`/`MAIL_FROM` (`MAIL_USERNAME`/`MAIL_PASSWORD` are Brevo's SMTP login/key from its SMTP & API settings, not the account password), and against MailHog via Testcontainers in `test` (a real SMTP server that captures instead of delivering, so integration tests exercise the actual SMTP path rather than mocking the email step). `BrevoApiEmailSender` (`@Profile("prod")`) calls Brevo's HTTP transactional email API (`https://api.brevo.com/v3/smtp/email`) instead, using a separate `BREVO_API_KEY` (not the SMTP one) via Spring's `RestClient` - Render, like most PaaS hosts, blocks outbound SMTP ports at the network level to fight spam, so the SMTP relay that works everywhere else times out there regardless of credentials. Both implementations require `MAIL_FROM` to be a sender address verified in Brevo. `PasswordResetTokenCleanupScheduler` sweeps expired entries (see `app.password-reset.*` properties), same pattern as `RefreshTokenCleanupScheduler`.
- **Idempotency**: `POST /giftcards/redeem` and `POST /giftcards/reserve` require an `Idempotency-Key` header — any mutating endpoint without a natural uniqueness guard is a candidate (`create`/`register` are already covered by their own unique constraints; `capture`/`release` are idempotent by target state — a retry that already reached the requested terminal state (e.g. re-capturing an already-CAPTURED hold) replays the same 200 response; a retry hitting a *different* terminal state (e.g. capturing an already-RELEASED hold) is a genuine conflict and returns 409). `IdempotencyKeyService` is endpoint-agnostic business-logic-wise, but keys are scoped by `(merchant_id, endpoint, idempotency_key)` — not just `(merchant_id, idempotency_key)` — the same way Stripe/PayPal/AWS do it, so a client reusing the same key value on two different endpoints (e.g. `reserve` then `redeem`) can never have one silently replay the other's cached response even if their request-hash inputs happen to coincide (`request_hash` only needs to catch reuse *within* the same endpoint with a different payload). It claims the key in its own transaction (REQUIRES_NEW) before the business logic runs, so concurrent duplicates are caught by the DB unique constraint; a completed claim replays its cached response (serialized as JSON, endpoint-specific DTO type), a failed one is discarded so retries can proceed cleanly. `IdempotencyKeyCleanupScheduler` sweeps expired entries (see `app.idempotency.*` properties).
- **Ledger partitioning**: `gift_card_ledger` is RANGE-partitioned by year on `created_at` (see `V21__partition_gift_card_ledger_by_date.sql`) — it's an append-only audit trail that grows forever, so partitioning keeps per-partition indexes/vacuum small and makes future retention (`DETACH PARTITION` + export + drop) a metadata-only operation instead of a slow `DELETE`. Yearly (not monthly) because the retention policy this supports is expressed in years and current queries don't filter by date range, so finer granularity would only add catalog/index overhead. Partitions are pre-created through 2029, plus a `gift_card_ledger_default` catch-all so an insert past that window degrades (lands in the catch-all) instead of failing.
  - **Automated from 2030 onward** (see `V24__automate_ledger_partition_maintenance.sql`): `pg_partman` creates new yearly partitions on a `pg_cron` schedule (`partman-maintenance-ledger`, daily at 03:00 UTC), so a yearly manual migration is no longer needed. Neon-only: `pg_cron` requires `cron.database_name` set to `neondb` via the Neon API (`PATCH /endpoints/{id}`, `pg_settings.cron.database_name`) followed by a compute restart — not doable via SQL, must be done once out-of-band per environment. `p2p_app` still has no DDL rights (V17); instead, a dedicated `partman_admin` role (created out-of-band, same reasoning as `p2p_app`) executes the cron job, but only through the `run_ledger_partition_maintenance()` `SECURITY DEFINER` wrapper function — attaching a partition requires table ownership, which Postgres has no lesser grant for, so `partman_admin` itself can do nothing beyond calling that one function.
  - **Not exercised by tests**: `pg_cron`/`pg_partman` aren't bundled in the plain `postgres:17` image used by Testcontainers/`docker-compose`, so every step in V24 is guarded to no-op where the extensions aren't installed — this automation was validated by hand against a Neon branch, not by `mvn test -P verify`.
  - `LedgerPartitionMonitorScheduler` runs weekly and only reads: it's now a safety net for the automation above (catches the `pg_cron` job silently failing) rather than the primary signal — it warns once less than a year of partitions remain, and errors if the catch-all partition ever receives a row (see `app.ledger.partition-monitor-interval-ms`). Actual archival/detachment of old partitions isn't implemented yet — this only lays the groundwork.

### Response Timing Header (X-Response-Time)
Every response includes an `X-Response-Time` header with the request processing time in milliseconds. This is a best practice for:
- **Monitoring**: Track endpoint performance and identify bottlenecks
- **Observability**: Integrate with APM tools and dashboards
- **Separation of concerns**: Timing is HTTP metadata (header), not business data (body)

**Implementation**: Automatically added by `ResponseTimeFilter` for all endpoints.

**Example**:
```
HTTP/1.1 200 OK
X-Response-Time: 125
Content-Type: application/json

{ "accessToken": "eyJ..." }
Set-Cookie: refresh_token=...; HttpOnly; Secure; SameSite=None; Path=/api/v1/auth
```

## 🔐 Authentication Endpoints

### POST /api/v1/auth/register
**Description**: Public self-service signup. Creates the `Merchant` record (business name) together with a single MERCHANT-role **owner** account (the submitted email/password — the owner's login, and the only account that can manage the merchant's other users). **No session is issued**: no access token in the body, no `refresh_token` cookie. A verification email is sent to the owner, and login is refused until the address is verified (see `POST /email-verification/confirm`). No service account or API key is created here — the owner requests one explicitly, later, via `POST /me/api-key`. Unauthenticated, rate-limited per client IP (max 10/minute, like `login`).

**Request** (RegisterRequest):
```json
{
  "email": "user@example.com",
  "password": "securePassword123",
  "merchantName": "Acme Corp"
}
```

**Response**: HTTP 201 Created, empty body, no cookie. The owner must confirm the verification email before logging in.

**Error Responses**:
- `400 Bad Request`: Invalid email format or blank/missing fields (including blank `merchantName`)
- `409 Conflict`: Email already registered
- `429 Too Many Requests`: Rate limit exceeded (max 10 attempts/minute per IP)
- `500 Internal Server Error`: Server error

**Logging**:
- `INFO`: "Registration attempt for email: u***@example.com"
- `INFO`: "Merchant registered successfully: merchantId: 1, owner: user@example.com"
- `WARN`: "Registration failed - email already exists: u***@example.com"

**Field Validation**:
- `email`: Required, must be valid email format, must be unique in database — becomes the owner's login
- `password`: Required, non-blank — the owner's password
- `merchantName`: Required, non-blank — becomes the new Merchant's business name

### GET /api/v1/auth/me
**Description**: Returns the profile of the calling user, so a front-end can bootstrap its session after login/refresh (who is logged in, which screens to show — e.g. `owner` gates the `/me/users/**` and `/me/api-key` screens). Requires authentication (JWT token), any role (MERCHANT and ADMIN). Read from the database, **not** from the JWT claims: a user deactivated after their access token was issued gets `401` here instead of a stale profile, so the front can log them out immediately (unlike other endpoints, which honour that token until it expires — see the known limitation under `deactivate`). Rejected with `403` if the caller authenticated via API key, since a profile belongs to a human account.

**Response** (CurrentUserResponse - HTTP 200):
```json
{
  "userId": 5,
  "email": "client@finovago.com",
  "role": "MERCHANT",
  "owner": true,
  "merchant": { "id": 1, "name": "Finovago Demo Merchant" }
}
```
`merchant` is `null` for an ADMIN (no merchant of its own). The password hash, API key and rate-limit quota are never exposed.

**Error Responses**:
- `401 Unauthorized`: Missing or invalid JWT token, or the account no longer exists / has been deactivated
- `403 Forbidden`: Caller authenticated via API key, not a human account
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/me/api-key
**Description**: Generates the caller's own merchant's API key for automated/backend integration use, or **rotates** it (previous secret stops working immediately) if one already exists. The key attaches directly to the merchant (`api_keys.merchant_id`) — no user account is created for it. Requires authentication (MERCHANT role) and the caller must be that merchant's owner — otherwise `403`.

**Response** (ApiKeyResponse - HTTP 200):
```json
{
  "keyPrefix": "fovak_7f3d9c2b1a4e",
  "apiKeySecret": "fovak_7f3d9c2b1a4e.kQ2f...-generated-once"
}
```
`apiKeySecret` is shown **only in this response** — there is no retrieval endpoint, so store it immediately or rotate again to get a new one. Present it on subsequent requests as `X-Api-Key: <apiKeySecret>` instead of a Bearer JWT.

**Error Responses**:
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Caller is not the merchant's owner account
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/me/api-key/revoke
**Description**: Disables the caller's own merchant's API key immediately, e.g. as an emergency response to a leaked secret — deliberately no separate credential-rotation endpoint, so cutting access is the fastest lever; call `POST /me/api-key` again afterwards to issue a fresh one. Idempotent: calling it with no active key is a no-op, not an error. Requires authentication (MERCHANT role) and the caller must be that merchant's owner.

**Response** (ApiKeyStatusResponse - HTTP 200): `{ "keyPrefix": "fovak_7f3d9c2b1a4e", "active": false }` (or `{ "keyPrefix": null, "active": false }` if no key existed).

**Error Responses**:
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Caller is not the merchant's owner account
- `500 Internal Server Error`: Server error

### GET /api/v1/auth/me/api-key
**Description**: Returns the current status of the caller's own merchant's API key (non-secret prefix, whether it's active, and when it was created/last rotated), for the key-management screen to render without any side effect — unlike `POST /me/api-key` (generates/rotates) or `POST /me/api-key/revoke`. The secret itself is **never** returned here; it is only ever shown once, in the response of `POST /me/api-key`. All fields are null/false if the merchant has no key yet. Requires authentication (MERCHANT role) and the caller must be that merchant's owner.

**Response** (ApiKeyInfoResponse - HTTP 200): `{ "keyPrefix": "fovak_7f3d9c2b1a4e", "active": true, "createdAt": "2026-09-26T15:30:00" }` (or `{ "keyPrefix": null, "active": false, "createdAt": null }` if no key exists).

**Error Responses**:
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Caller is not the merchant's owner account
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/me/users
**Description**: The caller's own merchant **owner** attaches a human employee account to their own merchant, self-service, no admin involved. `merchantId` is derived from the caller's JWT, never from the request. Requires authentication (MERCHANT role) **and** the caller must be that merchant's owner (not an employee, and not authenticated via API key) — otherwise `403`. There is no admin-side equivalent: if a merchant's owner account is ever unusable, restoring access requires direct DB intervention (not implemented as an endpoint).

**Request** (AddMerchantUserRequest):
```json
{
  "email": "employee@example.com",
  "password": "securePassword123"
}
```

**Response**: HTTP 201 Created, empty body. No token is issued and no cookie is set: the owner's own session is untouched, and the new employee logs in with the password the owner shared (via `POST /login`).

**Error Responses**:
- `400 Bad Request`: Invalid request body
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Caller is not the merchant's owner account
- `409 Conflict`: Email already registered
- `500 Internal Server Error`: Server error

### GET /api/v1/auth/me/users
**Description**: The caller's own merchant **owner** lists every human user account under their merchant (including themselves), to build a team-management page alongside `POST /me/users` (create) and activate/deactivate below. Not paginated - a merchant's employee headcount is small by nature, unlike gift cards. Requires authentication (MERCHANT role) and the caller must be that merchant's owner - otherwise `403`.

**Response** (List of MerchantUserResponse - HTTP 200):
```json
[
  { "userId": 1, "email": "owner@example.com", "owner": true, "active": true },
  { "userId": 2, "email": "employee@example.com", "owner": false, "active": true }
]
```

**Error Responses**:
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Caller is not the merchant's owner account
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/me/users/{userId}/deactivate
### POST /api/v1/auth/me/users/{userId}/activate
**Description**: Disable/re-enable a human employee account under the caller's own merchant, e.g. as an emergency response to leaked credentials (re-enabling doesn't restore a new password, the old one still applies once reactivated). Not used for cutting API key access - that's `POST /me/api-key/revoke` instead. Caller must be that merchant's owner; deactivating requires target user to belong to the caller's merchant (`404` otherwise, tenant existence never leaked), and the owner cannot deactivate their own account (`409`). Deactivating a user also revokes all of its active refresh tokens (immediate logout on next refresh/login attempt).

**Known limitation**: access tokens are stateless JWTs — `JwtAuthenticationFilter` checks signature/expiry only, no DB lookup per request. A token already issued before deactivation stays valid on any endpoint until it naturally expires (`application.security.jwt.access-token-expiration`, 15 min by default). Login and refresh are cut off immediately; an already-issued access token is not revoked early. Deliberate trade-off to avoid a DB/cache lookup on every authenticated request.

**Response** (UserStatusResponse - HTTP 200): `{ "userId": 5, "email": "employee@example.com", "active": false }`

**Error Responses**:
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Caller is not the merchant's owner account
- `404 Not Found`: User does not belong to the caller's merchant
- `409 Conflict`: Caller attempted to deactivate their own account
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/me/password
**Description**: Lets any authenticated human user change their own password, given the current one for confirmation. Requires authentication (JWT token) — rejected with `403` if the caller authenticated via API key, since a password belongs to a human account, not an automated integration (no role restriction otherwise: MERCHANT and ADMIN can both use it). Revokes all of the caller's active refresh tokens on success, logging out every other session — the access token already in use for this call stays valid until its own ~15 min expiry, same trade-off as user deactivation. Rate-limited per user id at the login capacity (`app.rate-limit.login-capacity`, not the merchant one), since this is a current-password-guessing surface like login rather than B2B traffic.

**Request** (ChangePasswordRequest):
```json
{
  "currentPassword": "oldSecurePass123",
  "newPassword": "N3wSecureP@ss"
}
```

**Response**: HTTP 204 No Content

**Error Responses**:
- `400 Bad Request`: Invalid request body, or `newPassword` doesn't meet complexity rules (min 8 chars, uppercase, lowercase, digit, special character)
- `401 Unauthorized`: Missing or invalid JWT token, or `currentPassword` is incorrect
- `403 Forbidden`: Caller authenticated via API key, not a human account
- `422 Unprocessable Entity`: `newPassword` is the same as `currentPassword`
- `429 Too Many Requests`: Rate limit exceeded
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/password-reset/request
**Description**: Starts a password reset for a forgotten password. If the email belongs to an active account, emails it a single-use reset token (`app.password-reset.expiration-minutes`, default 30 min) and invalidates any previously issued, still-valid token for that account. Always answers `202 Accepted` regardless of whether the email is registered, to avoid leaking which emails have an account. Unauthenticated (no login needed - that's the point). Rate-limited per client IP like `login` (account-enumeration surface).

**Request** (PasswordResetRequestRequest):
```json
{
  "email": "user@example.com"
}
```

**Response**: HTTP 202 Accepted (always, regardless of whether the email exists)

**Error Responses**:
- `400 Bad Request`: Invalid request body (missing or invalid email)
- `429 Too Many Requests`: Rate limit exceeded (max 10 attempts/minute per IP)
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/password-reset/confirm
**Description**: Completes a password reset using the single-use token received by email. Revokes all of the account's active refresh tokens on success, logging out every other session. Unauthenticated. Rate-limited per client IP like `login` (token-guessing surface).

**Request** (PasswordResetConfirmRequest):
```json
{
  "token": "3fa85f64-5717-4562-b3fc-2c963f66afa6",
  "newPassword": "N3wSecureP@ss"
}
```

**Response**: HTTP 204 No Content

**Error Responses**:
- `400 Bad Request`: Invalid request body, `newPassword` doesn't meet complexity rules, or the token is invalid/already used/expired (single generic message either way, to avoid leaking which)
- `429 Too Many Requests`: Rate limit exceeded (max 10 attempts/minute per IP)
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/email-verification/confirm
**Description**: Confirms an email address with the single-use token received by email (sent by `POST /register`, `POST /me/users`, or `POST /email-verification/resend`). Marks the account as verified, so it can log in. The token is single-use, expires after `app.email-verification.expiration-minutes` (default 1440 = 24 h), and is invalidated as soon as a newer one is issued for the same account. Unauthenticated. Rate-limited per client IP like `login` (token-guessing surface).

**Request** (EmailVerificationConfirmRequest):
```json
{
  "token": "3fa85f64-5717-4562-b3fc-2c963f66afa6"
}
```

**Response**: HTTP 204 No Content

**Error Responses**:
- `400 Bad Request`: Blank token, or the token is invalid/already used/expired (single generic message, `"error": "Bad Request"`)
- `429 Too Many Requests`: Rate limit exceeded (max 10 attempts/minute per IP)
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/email-verification/resend
**Description**: Sends a fresh verification email to an unverified account, invalidating any previously issued token for it. Always answers `202 Accepted`, whether the email is registered, unverified, or unknown, so it can't be used to enumerate accounts. Sends nothing for an already-verified account. Unauthenticated. Rate-limited per client IP like `login`, since each call sends an email.

**Request** (EmailVerificationResendRequest):
```json
{
  "email": "user@example.com"
}
```

**Response**: HTTP 202 Accepted (always)

**Error Responses**:
- `400 Bad Request`: Invalid or missing email
- `429 Too Many Requests`: Rate limit exceeded (max 10 attempts/minute per IP)
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/login
**Description**: Authenticate user with credentials. Returns the access token in the body. The refresh token is **never** in the body: it is set only as an `HttpOnly` cookie `refresh_token`, `Secure`, `SameSite=None`, `Path=/api/v1/auth`, `Max-Age` = refresh token expiry.

**Request** (LoginRequest):
```json
{
  "email": "user@example.com",
  "password": "securePassword123"
}
```

**Response** (AuthResponse - HTTP 200), plus the `refresh_token` cookie:
```json
{
  "accessToken": "eyJhbGc..."
}
```

**Error Responses**:
- `400 Bad Request`: Invalid email format or blank fields
- `401 Unauthorized`: Invalid email or password, or the account is deactivated
- `403 Forbidden`: Correct password but the email address is not verified yet (`"error": "Email Not Verified"`). Checked after the password, so it reveals nothing a guesser doesn't already know. The front should show a "check your inbox" screen and offer `POST /email-verification/resend`.
- `429 Too Many Requests`: Rate limit exceeded (max 10 attempts/minute per IP)
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/refresh
**Description**: Rotate refresh token and issue new access token. The refresh token is read **only** from the `refresh_token` cookie: no request body is accepted. The old refresh token is automatically revoked, and the rotated one is set back as the cookie (same attributes as login).

**Request**: no body. The browser sends the `refresh_token` cookie automatically.

**Response** (AuthResponse - HTTP 200), plus the rotated `refresh_token` cookie:
```json
{
  "accessToken": "eyJhbGc..."
}
```

**Error Responses**:
- `400 Bad Request`: `refresh_token` cookie missing or blank
- `401 Unauthorized`: Token expired, revoked, or invalid
- `403 Forbidden`: `Origin` header present but not in the CORS allowlist (see Refresh cookie origin guard)
- `500 Internal Server Error`: Server error

### POST /api/v1/auth/logout
**Description**: Revoke refresh token and invalidate future refresh attempts. The token is read only from the `refresh_token` cookie (no request body). On success, also clears the cookie (`Max-Age=0`). A failed logout leaves the cookie untouched.

**Request**: no body. The browser sends the `refresh_token` cookie automatically.

**Response**: HTTP 204 No Content

**Error Responses**:
- `400 Bad Request`: `refresh_token` cookie missing or blank
- `401 Unauthorized`: Token not found or already revoked
- `403 Forbidden`: `Origin` header present but not in the CORS allowlist (see Refresh cookie origin guard)
- `500 Internal Server Error`: Server error

## 🎁 Gift Card Endpoints

All gift card endpoints below are scoped to the calling MERCHANT's own tenant — `merchantId` is derived from the JWT, never accepted from the client. A gift card code only needs to be unique **within a merchant** (`UNIQUE(merchant_id, card_code)`); two different merchants may use the same code without collision. Looking up or redeeming another merchant's card returns `404 Not Found` (not `403`), so tenant existence is never leaked.

### GET /api/v1/giftcards
**Description**: Retrieve a paginated, filterable page of the caller's own gift cards ("my gift cards"), scoped to the caller's merchant. Requires authentication (MERCHANT role). For an ADMIN's cross-merchant view, see `GET /admin/merchants/{merchantId}/giftcards` instead (Admin - Merchant Management Endpoints below), which uses the same pagination/filtering/sorting but takes the merchant from the path rather than the JWT.

**Query Parameters**:
- `page` (int, optional, default `0`): 0-indexed page number
- `size` (int, optional, default `20`, max `100`): items per page
- `active` (boolean, optional): filter by active status
- `code` (String, optional): case-insensitive partial match on the gift card code
- `sortBy` (GiftCardSortField, optional, default `CARD_CODE`): one of `CARD_CODE`, `BALANCE`, `EXPIRATION_DATE`
- `sortDirection` (String, optional, default `ASC`): `ASC` or `DESC`

**Response** (PagedResponse<GiftCardResponse> - HTTP 200):
```json
{
  "content": [
    { "giftCardCode": "GC-12345", "balance": 150.0, "active": true, "expirationDate": "2025-12-31" }
  ],
  "page": 0,
  "size": 20,
  "totalElements": 1,
  "totalPages": 1
}
```

**Error Responses**:
- `400 Bad Request`: `page`/`size` out of range, or `sortBy`/`sortDirection` not a recognized value
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Insufficient permissions (MERCHANT role required)
- `500 Internal Server Error`: Database or unexpected server error

### GET /api/v1/giftcards/lookup/{code}
**Description**: Retrieve detailed information about a specific gift card by its code, scoped to the caller's merchant. Returns the card's current balance, active status, and expiration date. Requires authentication (MERCHANT role).

**Path Parameters**:
- `code` (String): The gift card code to look up

**Response** (GiftCardResponse - HTTP 200):
```json
{
  "giftCardCode": "GC-12345",
  "balance": 150.0,
  "active": true,
  "expirationDate": "2025-12-31"
}
```

**Error Responses**:
- `401 Unauthorized`: Missing or invalid JWT token
- `404 Not Found`: Gift card with specified code does not exist for the caller's merchant
- `429 Too Many Requests`: Rate limit exceeded (max 10 attempts/minute per IP)
- `500 Internal Server Error`: Database or unexpected server error

### GET /api/v1/giftcards/{code}/ledger
**Description**: Retrieve a page of the append-only history of balance-affecting operations (creation, redemptions, holds) for a specific gift card, scoped to the caller's merchant. Useful for customer support ("why did my balance change") without querying the database directly. Entries are always returned oldest first — chronological order is fixed, not caller-selectable, since this is an audit trail (unlike `GET /giftcards`'s `sortBy`, there is no equivalent here). Requires authentication (MERCHANT role).

**Path Parameters**:
- `code` (String): The gift card code

**Query Parameters**:
- `page` (int, optional, default `0`): 0-indexed page number
- `size` (int, optional, default `20`, max `100`): items per page

**Response** (PagedResponse<LedgerEntryResponse> - HTTP 200):
```json
{
  "content": [
    {
      "entryType": "CREATION",
      "amount": 100.00,
      "balanceAfter": 100.00,
      "holdId": null,
      "createdAt": "2026-07-23T15:30:00",
      "actor": "merchant@example.com"
    },
    {
      "entryType": "REDEMPTION",
      "amount": 30.00,
      "balanceAfter": 70.00,
      "holdId": null,
      "createdAt": "2026-07-24T09:12:00",
      "actor": "SYSTEM / integration@example.com"
    }
  ],
  "page": 0,
  "size": 20,
  "totalElements": 2,
  "totalPages": 1
}
```

**Error Responses**:
- `400 Bad Request`: `page`/`size` out of range
- `401 Unauthorized`: Missing or invalid JWT token
- `404 Not Found`: Gift card with specified code does not exist for the caller's merchant
- `429 Too Many Requests`: Rate limit exceeded (max 10 attempts/minute per IP)
- `500 Internal Server Error`: Database or unexpected server error

### POST /api/v1/giftcards/redeem
**Description**: Redeem a specified amount from a gift card using its code, scoped to the caller's merchant. The request is processed asynchronously. Requires authentication (MERCHANT role).

**Idempotency**: Requires an `Idempotency-Key` header (client-generated, e.g. a UUID, one per redemption attempt — not per HTTP call). If the connection drops before the response arrives, retry the exact same request with the **same** key: a request that already completed replays its cached result instead of deducting the balance again. Reusing a key with a different `giftCardCode`/`amount` returns `409 Conflict`, as does retrying while the original request is still in flight. Keys are scoped per merchant and per endpoint (the same key value can be reused on a different endpoint without conflict) and expire after `app.idempotency.ttl-hours` (default 24h; swept by `IdempotencyKeyCleanupScheduler`).

**Request** (RedemptionRequest):
```json
{
  "giftCardCode": "GC-12345",
  "amount": 50.0
}
```
Header: `Idempotency-Key: 550e8400-e29b-41d4-a716-446655440000`

**Response** (RedemptionResponse - HTTP 202 Accepted):
```json
{
  "status": "SUCCESS",
  "deductedAmount": 50.0,
  "remainingBalance": 100.0,
  "remainingToPay": 0.0
}
```

**Error Responses**:
- `400 Bad Request`: Invalid request body (missing or invalid fields), or missing `Idempotency-Key` header
- `401 Unauthorized`: Missing or invalid JWT token
- `404 Not Found`: Gift card with specified code does not exist for the caller's merchant
- `409 Conflict`: `Idempotency-Key` reused with a different request payload, or a request with this key is still being processed
- `422 Unprocessable Entity`: Card is inactive or has expired (an amount exceeding the balance is NOT an error — the response returns `SUCCESS` with a non-zero `remainingToPay`)
- `429 Too Many Requests`: Rate limit exceeded (max 10 attempts/minute per IP)
- `500 Internal Server Error`: Server error

### POST /api/v1/giftcards/refund
**Description**: Reverses a specific prior `REDEMPTION` entry, scoped to the caller's merchant, exclusively through a new `REFUND` ledger entry (never a direct balance edit). Identified by `redemptionLedgerEntryId` (from `GET /{code}/ledger`). Capped at what's left to refund on that entry (its original amount minus any prior refunds against it). Callable by a human merchant account or the merchant's own API key (e.g. their checkout backend auto-triggering a refund when it registers a customer return) — since a refund is structurally bounded by a real prior transaction, unlike `/credit` below.

Deliberately allowed on an inactive/expired card — refunding exists specifically to fix a problem, so blocking on that same problem's status would defeat the purpose. Requires authentication (MERCHANT role).

**Idempotency**: Requires an `Idempotency-Key` header, same semantics as `redeem`/`reserve` — a retry with the same key replays the cached result instead of refunding twice. The hash covers `giftCardCode`/`amount`/`redemptionLedgerEntryId` (not `reason`, so rewording a justification on retry doesn't trigger a spurious `409`).

**Request** (RefundRequest):
```json
{
  "giftCardCode": "GC-12345",
  "amount": 30.0,
  "redemptionLedgerEntryId": 987,
  "reason": null
}
```
Header: `Idempotency-Key: 550e8400-e29b-41d4-a716-446655440000`

**Response** (RefundResponse - HTTP 200 OK):
```json
{
  "status": "SUCCESS",
  "refundedAmount": 30.0,
  "newBalance": 130.0
}
```

**Error Responses**:
- `400 Bad Request`: Invalid request body (missing or invalid fields), or missing `Idempotency-Key` header
- `401 Unauthorized`: Missing or invalid JWT token
- `404 Not Found`: Gift card does not exist for the caller's merchant, or `redemptionLedgerEntryId` does not reference an entry on this card
- `409 Conflict`: `Idempotency-Key` reused with a different request payload, or a request with this key is still being processed
- `422 Unprocessable Entity`: `redemptionLedgerEntryId` does not reference a `REDEMPTION` entry, or the refund amount exceeds what's left to refund on it
- `429 Too Many Requests`: Rate limit exceeded (max 300 requests/minute per merchant)
- `500 Internal Server Error`: Server error

### POST /api/v1/giftcards/credit
**Description**: Adds a free-form manual credit onto a gift card, scoped to the caller's merchant, not tied to any prior redemption, exclusively through a new `ADJUSTMENT` ledger entry (never a direct balance edit). Requires a `reason` (audit trail for support/finance) — unlike `/refund`, there's no structural cap on this amount, so **only a human merchant account may call it**: rejected with `403` if the caller authenticated via the merchant's API key, since a free-form credit must be asserted by a person, not an automated script.

Deliberately allowed on an inactive/expired card — crediting exists specifically to fix a problem, so blocking on that same problem's status would defeat the purpose. Requires authentication (MERCHANT role).

**Idempotency**: Requires an `Idempotency-Key` header, same semantics as `redeem`/`reserve` — a retry with the same key replays the cached result instead of crediting twice. The hash covers `giftCardCode`/`amount` (not `reason`).

**Request** (CreditRequest):
```json
{
  "giftCardCode": "GC-12345",
  "amount": 20.0,
  "reason": "Goodwill gesture - support ticket #123"
}
```
Header: `Idempotency-Key: 550e8400-e29b-41d4-a716-446655440000`

**Response** (CreditResponse - HTTP 200 OK):
```json
{
  "status": "SUCCESS",
  "creditedAmount": 20.0,
  "newBalance": 70.0
}
```

**Error Responses**:
- `400 Bad Request`: Invalid request body (missing or invalid fields, or missing `reason`), or missing `Idempotency-Key` header
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Caller authenticated via API key, not a human merchant account
- `404 Not Found`: Gift card does not exist for the caller's merchant
- `409 Conflict`: `Idempotency-Key` reused with a different request payload, or a request with this key is still being processed
- `429 Too Many Requests`: Rate limit exceeded (max 300 requests/minute per merchant)
- `500 Internal Server Error`: Server error

### POST /api/v1/giftcards/create
**Description**: Create a new gift card with the specified code and initial balance, under the caller's own merchant. Requires authentication (MERCHANT role). Gift card code must be unique within that merchant.

**Request** (GiftCardCreateRequest):
```json
{
  "giftCardCode": "GC-12345",
  "balance": 1000.0,
  "active": true,
  "expirationDate": "2025-12-31"
}
```

**Response** (GiftCardResponse - HTTP 201 Created):
```json
{
  "giftCardCode": "GC-12345",
  "balance": 1000.0,
  "active": true,
  "expirationDate": "2025-12-31"
}
```

**Error Responses**:
- `400 Bad Request`: Invalid request body (missing or invalid fields)
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Insufficient permissions (MERCHANT role required — ADMIN cannot create gift cards, it has no merchant of its own)
- `409 Conflict`: Gift card code already exists for this merchant
- `500 Internal Server Error`: Database or unexpected server error

### POST /api/v1/giftcards/{code}/deactivate
### POST /api/v1/giftcards/{code}/activate
**Description**: Block/re-enable a gift card from further use, scoped to the caller's merchant — e.g. a lost/stolen physical card or a fraud report. Doesn't touch the balance (unlike `drainCard()`, the side effect of a redemption that exhausts the balance) and isn't recorded in the ledger (see `GET /{code}/ledger`), since the ledger is scoped to balance-affecting operations and this isn't one — same reasoning as merchant/user activate/deactivate, which also don't ledger. Idempotent by target state: deactivating an already-inactive card (or activating an already-active one) simply replays the same status, not an error — unlike hold capture/release, `active` isn't a terminal state machine, just a flag. Reactivating does not bypass expiration: `ensureUsable()` still independently checks `expirationDate` on the next `redeem`/`reserve`. Requires authentication (MERCHANT role).

**Response** (GiftCardStatusResponse - HTTP 200): `{ "giftCardCode": "GC-12345", "active": false }`

**Error Responses**:
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Insufficient permissions (MERCHANT role required)
- `404 Not Found`: Gift card with specified code does not exist for the caller's merchant
- `500 Internal Server Error`: Database or unexpected server error

### GET /api/v1/giftcards/stats
**Description**: Aggregate stats for a merchant dashboard, scoped to the caller's own merchant: total balance held on active cards, active/inactive card counts, plus a daily time series of redemption activity over a requested window, for a chart. Requires authentication (MERCHANT role).

Covers both ways a card's balance actually gets debited — a direct `REDEMPTION`, and a captured hold (`HOLD_CAPTURED`; see `GiftCardHoldService#capture`, the only point at which a hold's earmark becomes a real balance mutation). `HOLD_PLACED`/`HOLD_RELEASED` are excluded on purpose — no money moves until capture. A `REFUND` is **not** netted out of the totals: a fully-refunded redemption still counts as redeemed that day. Every day in the requested window is present in `redemptionsPerDay`, even with zero activity (`count: 0`, `totalAmount: 0.00`) — no gaps for the chart to fill in. No `404` case: this is an aggregate over the whole merchant, not a lookup of one card, so a merchant with zero gift cards just gets zeros back.

**Query Parameters**:
- `days` (int, optional, default `30`, min `1`, max `90`): size of the `redemptionsPerDay` window, in calendar days including today

**Response** (DashboardStatsResponse - HTTP 200):
```json
{
  "totalActiveBalance": 15420.50,
  "activeCards": 142,
  "inactiveCards": 8,
  "totalRedeemedInPeriod": 3200.00,
  "redemptionsPerDay": [
    { "date": "2026-09-26", "count": 0, "totalAmount": 0.00 },
    { "date": "2026-09-27", "count": 12, "totalAmount": 450.00 },
    { "date": "2026-09-28", "count": 5, "totalAmount": 120.00 }
  ]
}
```

**Error Responses**:
- `400 Bad Request`: `days` out of range
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Insufficient permissions (MERCHANT role required)
- `500 Internal Server Error`: Database or unexpected server error

## 🏢 Admin - Merchant Management Endpoints

All endpoints below require authentication (ADMIN role) and are unpaginated, like `GET /me/users` — see Architecture Summary for the enforcement details of activate/deactivate.

### GET /api/v1/admin/merchants
**Description**: Lists every merchant across the platform, for the ADMIN merchant-management screen.

**Response** (List of MerchantResponse - HTTP 200):
```json
[
  { "merchantId": 1, "name": "Finovago Demo Merchant", "contactEmail": "client@finovago.com", "active": true, "rateLimitCapacity": null }
]
```

**Error Responses**:
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Insufficient permissions (ADMIN role required)
- `500 Internal Server Error`: Server error

### GET /api/v1/admin/merchants/{merchantId}/users
**Description**: Lists the human user accounts belonging to a given merchant, for the ADMIN merchant-detail screen (alongside its activate/deactivate/rate-limit controls). Same response shape as `GET /me/users`.

**Response** (List of MerchantUserResponse - HTTP 200): see `GET /me/users` above.

**Error Responses**:
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Insufficient permissions (ADMIN role required)
- `404 Not Found`: Merchant does not exist
- `500 Internal Server Error`: Server error

### GET /api/v1/admin/merchants/{merchantId}/giftcards
**Description**: Retrieve a page of a given merchant's gift cards, optionally filtered by active status and/or a partial code match, for the ADMIN merchant-detail screen. Same pagination/filtering/sorting as `GET /giftcards` ("my gift cards") — see that endpoint for the query parameters — except `merchantId` comes from the path instead of the JWT, since an ADMIN has no merchant of its own to derive it from. Replaces the old unpaginated `GET /giftcards/list` (removed), which dumped every merchant's cards at once and didn't scale.

**Query Parameters**: same as `GET /giftcards` (`page`, `size`, `active`, `code`, `sortBy`, `sortDirection`).

**Response** (PagedResponse<GiftCardResponse> - HTTP 200): same shape as `GET /giftcards`.

**Error Responses**:
- `400 Bad Request`: `page`/`size` out of range, or `sortBy`/`sortDirection` not a recognized value
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Insufficient permissions (ADMIN role required)
- `404 Not Found`: Merchant does not exist
- `500 Internal Server Error`: Server error

### POST /api/v1/admin/merchants/{merchantId}/deactivate
### POST /api/v1/admin/merchants/{merchantId}/activate
**Description**: Disable/re-enable a merchant. Deactivating blocks login and refresh for all of its users, blocks its API key, and revokes all of its users' active refresh tokens — see Architecture Summary for the exact enforcement points and known limitations (stateless JWT expiry, API key cache TTL).

**Response** (MerchantStatusResponse - HTTP 200): `{ "merchantId": 1, "name": "Finovago Demo Merchant", "active": false }`

**Error Responses**:
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Insufficient permissions (ADMIN role required)
- `404 Not Found`: Merchant does not exist
- `500 Internal Server Error`: Server error

### POST /api/v1/admin/merchants/{merchantId}/rate-limit-capacity
**Description**: Overrides the requests/minute capacity used for that merchant's redeem/lookup/reserve/refund/credit rate limit (see `RateLimitFilter`). A `null` `rateLimitCapacity` clears the override, falling back to the app-wide default (`app.rate-limit.merchant-capacity`).

**Request** (SetRateLimitCapacityRequest):
```json
{
  "rateLimitCapacity": 500
}
```

**Response** (RateLimitCapacityResponse - HTTP 200): `{ "merchantId": 1, "rateLimitCapacity": 500 }`

**Error Responses**:
- `400 Bad Request`: `rateLimitCapacity` is not null and not greater than zero
- `401 Unauthorized`: Missing or invalid JWT token
- `403 Forbidden`: Insufficient permissions (ADMIN role required)
- `404 Not Found`: Merchant does not exist
- `500 Internal Server Error`: Server error

## 📦 DTOs

### RegisterRequest
Used for merchant registration (POST /api/v1/auth/register) — describes the new merchant's **owner** account
- `email` (String): Owner's email, must be unique, validated with @Email
- `password` (String): Owner's password, non-blank
- `merchantName` (String): Business name for the new Merchant created alongside this user, non-blank

### EmailVerificationConfirmRequest
Used to confirm an email address (POST /api/v1/auth/email-verification/confirm)
- `token` (String): Raw single-use verification token received by email, non-blank

### EmailVerificationResendRequest
Used to resend the verification email (POST /api/v1/auth/email-verification/resend)
- `email` (String): Email of the account, validated with @Email

### CurrentUserResponse
Response for GET /api/v1/auth/me
- `userId` (Long): Id of the authenticated user
- `email` (String): Email of the authenticated user
- `role` (String): `ADMIN` or `MERCHANT`
- `owner` (boolean): Whether the user owns their merchant (always false for an ADMIN)
- `merchant` (object, nullable): `{ "id": Long, "name": String }` of the user's merchant, null for an ADMIN

### ApiKeyResponse
Response for generating/rotating the merchant's API key (POST /api/v1/auth/me/api-key)
- `keyPrefix` (String): Non-secret prefix identifying this key, safe to log or display
- `apiKeySecret` (String): Plaintext API key (`{keyPrefix}.{secret}`) — shown only in this response, never retrievable again

### ApiKeyStatusResponse
Response for revoking the merchant's API key (POST /api/v1/auth/me/api-key/revoke)
- `keyPrefix` (String, nullable): Prefix of the affected key, null if none existed
- `active` (boolean): Always false after this call

### ApiKeyInfoResponse
Response for reading the merchant's API key status (GET /api/v1/auth/me/api-key) — never includes the secret
- `keyPrefix` (String, nullable): Non-secret prefix of the key, null if no key exists
- `active` (boolean): Whether the key is currently active, false if no key exists
- `createdAt` (LocalDateTime, nullable): When the key was generated or last rotated, null if no key exists

### AddMerchantUserRequest
Used to attach a human employee to a merchant, self-service by that merchant's owner (POST /api/v1/auth/me/users) — always creates a human account; API-key-style automated access is managed separately via POST /me/api-key
- `email` (String): New employee's email, must be unique
- `password` (String): New employee's password, non-blank

### MerchantUserResponse
A single user of GET /api/v1/auth/me/users's response list (also reused by GET /api/v1/admin/merchants/{merchantId}/users)
- `userId` (Long): Id of the user
- `email` (String): Email of the user
- `owner` (boolean): Whether this user owns the merchant (can manage its other users)
- `active` (boolean): Whether the user is active

### MerchantResponse
A single merchant of GET /api/v1/admin/merchants's response list
- `merchantId` (Long): Id of the merchant
- `name` (String): Business name of the merchant
- `contactEmail` (String, nullable): Contact email of the merchant
- `active` (boolean): Whether the merchant is active (see Architecture Summary for what that blocks)
- `rateLimitCapacity` (Integer, nullable): Requests/minute override, null means the app-wide default applies

### MerchantStatusResponse
Response for POST /api/v1/admin/merchants/{merchantId}/activate and .../deactivate
- `merchantId` (Long): Id of the affected merchant
- `name` (String): Business name of the affected merchant
- `active` (boolean): The merchant's active status after this call

### SetRateLimitCapacityRequest
Used to override a merchant's rate limit capacity (POST /api/v1/admin/merchants/{merchantId}/rate-limit-capacity)
- `rateLimitCapacity` (Integer, nullable): Requests/minute override, must be greater than zero if provided; null clears the override

### RateLimitCapacityResponse
Response for POST /api/v1/admin/merchants/{merchantId}/rate-limit-capacity
- `merchantId` (Long): Id of the affected merchant
- `rateLimitCapacity` (Integer, nullable): The override now in effect, null means the app-wide default applies

### ChangePasswordRequest
Used for self-service password change (POST /api/v1/auth/me/password)
- `currentPassword` (String): Caller's current password, non-blank, for confirmation
- `newPassword` (String): New password, non-blank, must be at least 8 characters with an uppercase letter, a lowercase letter, a digit, and a special character

### PasswordResetRequestRequest
Used to start a password reset (POST /api/v1/auth/password-reset/request)
- `email` (String): Email to send the reset token to, if it belongs to an active account

### PasswordResetConfirmRequest
Used to complete a password reset (POST /api/v1/auth/password-reset/confirm)
- `token` (String): Raw single-use reset token received by email, non-blank
- `newPassword` (String): New password, non-blank, must be at least 8 characters with an uppercase letter, a lowercase letter, a digit, and a special character

### UserStatusResponse
Response for POST /api/v1/auth/me/users/{userId}/activate and .../deactivate
- `userId` (Long): Id of the affected user
- `email` (String): Email of the affected user
- `active` (boolean): The user's active status after this call

### LoginRequest
Used for authentication (POST /api/v1/auth/login)
- `email` (String): User's registered email
- `password` (String): User's password

### AuthResponse
Response body of the endpoints that start a session (login, refresh)
- `accessToken` (String): JWT access token (bearer token for API requests)

The refresh token is never in the body: it travels only in the `refresh_token` HttpOnly cookie (see login/refresh/logout). `AuthTokens` is the service-internal pair the controller splits between body and cookie.

### GiftCardResponse
Response containing gift card details
- `giftCardCode` (String): Unique gift card code
- `balance` (double): Current balance
- `active` (boolean): Indicates if the gift card is active
- `expirationDate` (LocalDate): Expiration date
- `merchantId` (Long): Id of the merchant that owns this gift card

### GiftCardStatusResponse
Response for POST /api/v1/giftcards/{code}/activate and .../deactivate
- `giftCardCode` (String): Code of the affected gift card
- `active` (boolean): The gift card's active status after this call

### PagedResponse<T>
Generic wrapper for any paginated list response (e.g. GET /api/v1/giftcards, GET /api/v1/giftcards/{code}/ledger)
- `content` (List<T>): The items in this page
- `page` (int): Current page number (0-indexed)
- `size` (int): Items per page
- `totalElements` (long): Total number of items across all pages
- `totalPages` (int): Total number of pages

### GiftCardSortField
Enum of sortable fields for GET /api/v1/giftcards's `sortBy` parameter
- `CARD_CODE`, `BALANCE`, `EXPIRATION_DATE`

### GiftCardCreateRequest
Used for creating new gift cards (POST /api/v1/giftcards/create)
- `giftCardCode` (String): Unique gift card code
- `balance` (double): Initial balance
- `active` (boolean): Is the card active at creation
- `expirationDate` (LocalDate): Expiration date (optional, defaults to 2 years from now)

### RedemptionRequest
Used for redeeming gift cards (POST /api/v1/giftcards/redeem)
- `giftCardCode` (String): Gift card code to redeem
- `amount` (double): Amount to redeem (must be > 0)

### RedemptionResponse
Response for redemption operations
- `status` (String): Redemption status (e.g., "SUCCESS")
- `deductedAmount` (double): Amount successfully deducted
- `remainingBalance` (double): Balance after deduction
- `remainingToPay` (double): Amount still owed if balance was insufficient

### LedgerEntryResponse
A single entry in a `PagedResponse<LedgerEntryResponse>` (GET /api/v1/giftcards/{code}/ledger)
- `entryType` (String): Kind of operation (CREATION, REDEMPTION, HOLD_PLACED, HOLD_CAPTURED, HOLD_RELEASED, REFUND, ADJUSTMENT)
- `amount` (BigDecimal): Amount involved in this operation
- `balanceAfter` (BigDecimal): Gift card balance immediately after this operation
- `holdId` (Long, nullable): Identifier of the related hold, if any
- `createdAt` (LocalDateTime): Timestamp at which this entry was recorded
- `actor` (String, nullable): Who triggered this operation — the user's email, `"SYSTEM"` if it was an API-key-authenticated call, `"Deleted user"` if the account no longer exists, or `"Unknown"` for entries recorded before this field existed
- `reason` (String, nullable): Operator-supplied justification — set for ADJUSTMENT (mandatory when created) and optionally for REFUND, null otherwise

### RefundRequest
Used for refunding gift cards against a prior redemption (POST /api/v1/giftcards/refund)
- `giftCardCode` (String): Gift card code to refund
- `amount` (BigDecimal): Amount to refund (must be > 0)
- `redemptionLedgerEntryId` (Long): Id of the REDEMPTION ledger entry being refunded
- `reason` (String, nullable): Optional justification, max 500 chars — the link to the original redemption is usually enough on its own

### RefundResponse
Response for a successful refund operation
- `status` (String): Refund status (e.g., "SUCCESS")
- `refundedAmount` (BigDecimal): Amount refunded to the card
- `newBalance` (BigDecimal): Balance after this refund

### CreditRequest
Used for free-form manual credits, not tied to any redemption (POST /api/v1/giftcards/credit) — only callable by a human merchant account, not an API key
- `giftCardCode` (String): Gift card code to credit
- `amount` (BigDecimal): Amount to credit (must be > 0)
- `reason` (String): Mandatory justification, max 500 chars

### CreditResponse
Response for a successful credit operation
- `status` (String): Credit status (e.g., "SUCCESS")
- `creditedAmount` (BigDecimal): Amount credited to the card
- `newBalance` (BigDecimal): Balance after this credit

### DashboardStatsResponse
Response for GET /api/v1/giftcards/stats
- `totalActiveBalance` (BigDecimal): Sum of the balance of every active gift card
- `activeCards` (long): Number of active gift cards
- `inactiveCards` (long): Number of inactive (deactivated) gift cards
- `totalRedeemedInPeriod` (BigDecimal): Sum of amounts redeemed (REDEMPTION + HOLD_CAPTURED) over the requested period
- `redemptionsPerDay` (List<DailyRedemptionStat>): One entry per day in the requested period, oldest first, zero-filled for days with no activity

### DailyRedemptionStat
One point of `DashboardStatsResponse.redemptionsPerDay`
- `date` (LocalDate): Calendar day this entry covers
- `count` (long): Number of balance-debiting ledger entries (REDEMPTION + HOLD_CAPTURED) recorded on this day
- `totalAmount` (BigDecimal): Total amount redeemed on this day

## ⚠️ Error Responses

All error responses follow this standard structure:
```json
{
  "error": "Error Type",
  "message": "Detailed description of what went wrong"
}
```

The correlation ID is **not** duplicated in the body — it is already returned on every response (success or error) via the `X-Correlation-Id` header, which is what you use to trace a request in Grafana/Loki.

### Common HTTP Status Codes
- **400 Bad Request**: Invalid request body or validation failure
- **401 Unauthorized**: Missing or invalid JWT token
- **403 Forbidden**: Insufficient permissions (role-based access denied)
- **404 Not Found**: Resource doesn't exist
- **409 Conflict**: Resource already exists (e.g., duplicate email or gift card code)
- **422 Unprocessable Entity**: Business logic error (e.g., expired card, insufficient balance)
- **500 Internal Server Error**: Server-side error

### UserAlreadyExistsException
**HTTP Status**: 409 Conflict
**When**: Attempt to register with email that already exists in database
**Response Body**:
```json
{
  "error": "Conflict",
  "message": "Email already registered"
}
```

## 📌 Conventions
- Use `@Valid` for DTO validation
- Async operations return CompletableFuture or HTTP 202 (Accepted)
- All endpoints require JWT (except /api/v1/auth/login, /api/v1/auth/refresh, /api/v1/auth/logout). `/api/v1/auth/register`, `/api/v1/auth/password-reset/*` and `/api/v1/auth/email-verification/*` are public (rate-limited per IP).
- **New `User` is unverified**: `new User(...)` starts with `emailVerified = false`, so login is refused until the email is confirmed. Dev seed accounts are marked verified explicitly in `DevDataSeeder`. In integration tests, build users that must log in with `TestUsers.verified(...)` (in `com.finovago.p2p.integration`), never a bare `new User(...)`. Use `MailHogInbox` to read a token out of an email the app really sent.
- **CORS**: never add `*`/wildcard origins to `CorsConfig`. `allowCredentials(true)` is on for the refresh cookie, so any new cookie-reading endpoint must be added to the origin guard (see Architecture Summary). New front-end origins go in `CORS_ALLOWED_ORIGINS`, not in code.
- Profiles: dev (PostgreSQL via docker-compose, DEBUG), prod (PostgreSQL, INFO), test (PostgreSQL via Testcontainers, random port)
- **Response timing**: All responses include `X-Response-Time` header (milliseconds). This is HTTP metadata only—never add timing to DTOs.
- **Correlation id & response timing filters run before Spring Security** (`@Order(Ordered.HIGHEST_PRECEDENCE)` on `MdcFilter`/`ResponseTimeFilter`) so that even 401/403 responses rejected by Security itself carry `X-Correlation-Id`/`X-Response-Time` — don't remove that ordering.
- **Tenant scoping**: never trust a client-supplied `merchantId` for gift card operations — it always comes from the authenticated principal's JWT/API key (`CurrentUserContext`).
- **Swagger groups**: `OpenApiConfig`'s `public-api`/`customer-api`/`admin-api` groups are explicit path allowlists (`pathsToMatch`), separate from `@Operation`/`@ApiResponses` annotations on the controller method. A new endpoint can be fully annotated and still be invisible in Swagger UI if its path isn't added to the right group — this has already happened twice (`GET /auth/me`, `GET /giftcards`). Always add the new path to `OpenApiConfig` in the same commit as the endpoint.
- **SecurityConfig role routes**: `SecurityConfig`'s `MERCHANT_ROUTES`/`ADMIN_ROUTES` arrays are a second, separate path allowlist from `OpenApiConfig`'s — a new `/api/v1/giftcards/**` endpoint not added here falls through to the default `.anyRequest().authenticated()` rule, which accepts **any** authenticated role (ADMIN included), not just MERCHANT. Caught live on `GET /giftcards/stats`: an ADMIN caller reached the controller/service, which then threw an unhandled `IllegalStateException` from `CurrentUserContext.currentMerchantId()` (no merchant on an ADMIN principal) as a raw `500` with a full stack trace in the body, instead of a clean `403`. Always add a new gift card path to `MERCHANT_ROUTES` (or `ADMIN_ROUTES`) in the same commit as the endpoint, and cover it with a `should_returnForbidden_when_callerIsAdmin`-style integration test (see `GiftCardListIntegrationTest`) — that test would have caught this immediately instead of it surfacing as a raw 500 during manual smoke testing.
- **Swagger schema for `PagedResponse<T>` endpoints**: don't annotate the `200` `@ApiResponse` with an explicit `content = @Content(schema = @Schema(implementation = PagedResponse.class))` — that pins springdoc to the raw generic class, so `content` shows up in Swagger as `items: { type: object }` instead of the actual DTO's fields. Leave `content` off the `@ApiResponse` entirely (just `description`) and springdoc auto-resolves the concrete generic from the controller method's real return type (e.g. `PagedResponseLedgerEntryResponse`, with `content.items` correctly `$ref`-ing `LedgerEntryResponse`). Already happened once for `GET /giftcards` before the ledger pagination fixed both at once — check the live `/api-docs/customer-api` output, not just that the annotation compiles, when adding a new paginated endpoint.
- **Swagger UI in prod**: deliberately exposed on the real prod deployment (`springdoc.api-docs.enabled`/`swagger-ui.enabled` read `SWAGGER_ENABLED` in `application-prod.properties`, defaulting to `false` if the env var is ever missing), unlike what a real company's prod would do — this is a portfolio project meant to be reviewed, and Swagger UI is the fastest way for a reviewer to see the API's shape without reading the source. Accepted as low-risk: the specs expose no secrets, every documented endpoint is already reachable from the public internet regardless of Swagger (that's the whole point of the API), and sensitive/mutating routes stay behind JWT + rate limiting either way — Swagger only adds discoverability and a "try it out" convenience, not new attack surface. `OpenApiConfig` declares a global `bearerAuth` security requirement so a reviewer can paste a JWT via the "Authorize" button and exercise authenticated endpoints from the UI. Toggled via `SWAGGER_ENABLED` (Render env var) instead of hardcoded, so it can be turned off without a redeploy if that's ever needed.

## 👥 Admin User Setup

**Production**: Admin user is automatically created via V4 Flyway migration:
- Email: `admin@finovago.com`
- Password: `admin123` (⚠️ **Change immediately after first login**)
- See [docs/PRODUCTION_SETUP.md](docs/PRODUCTION_SETUP.md) for customization

**Development**: a fresh dev database only has the V4 admin. Run `.\scripts\reset-dev.ps1` to wipe it and load the demo dataset (see "Dev data seeding" below). Seeded accounts:
- `admin@finovago.com` / `admin123` (role: ADMIN, no merchant)
- `client@finovago.com` / `client123` (role: MERCHANT, owner of the seeded "Finovago Demo Merchant" — can call `/credit` and manage other users via `/me/users/**`)
- Every other seeded account (other merchants' owners and employees, e.g. `owner@librairie-du-coin.example.com`) uses `Passw0rd!`
- An API key for the demo merchant (no user account involved), printed in the job's output (`API key for Finovago Demo Merchant (dev only): ...`), used for exercising API-key-restricted paths like `/credit`'s 403 via the `X-Api-Key` header

### Dev data seeding
`.\scripts\reset-dev.ps1` runs the app once as a job under the `dev,seed` profiles (`devseed` package): wipes every table but `flyway_schema_history`, then loads 5 merchants / 13 users / 141 gift cards and 60 days of activity (redemptions, holds in every status, refunds, credits). The dataset itself is plain data in `SeedCatalog`; `DevDataSeeder` (accounts, cards, final states) and `DevActivitySeeder` (history) load it. Deterministic apart from dates (relative to today). Non-obvious points:
- **Not an endpoint, not a startup flag**: every bean is `@Profile("dev & seed")`, so a normal run can't wipe anything, and there's no HTTP route to misconfigure into prod. `LocalDatabaseGuard` additionally refuses any non-localhost JDBC URL.
- **Runs as the schema owner** (`spring.flyway.*`, via `SchemaOwnerJdbc`), not `p2p_app`: V17 gives `p2p_app` no `TRUNCATE` and no `UPDATE` on `gift_card_ledger`. It's a dedicated wrapper type, not a `JdbcTemplate`/`DataSource` bean, because Boot's auto-configuration would otherwise back off and swap the app's own connection for the privileged one.
- **Goes through the real services**, impersonating the merchant's users (`SeedSecurityContext`), so balances and ledger entries can't drift from what the app would produce. Only timestamps are rewritten afterwards (`SeedTimeMachine`), since services always stamp "now".
- **Per-card ledger order is an invariant**: `findBalanceDiscrepancies` trusts the most recent entry by `created_at`, so an operation must never be stamped earlier than the card's last entry (`TrackedCard.lastEntryAt`). Overlapping a hold's capture with the next operation on the same card broke this once.
- `DEACTIVATED`/`EXPIRED` cards are created usable and only reach that state after their history, so they have a ledger worth looking at.
- **Adding a table** needs nothing (the reset reads the catalog). **Adding a ledger entry type or a new balance-affecting operation** should get a matching operation in `DevActivitySeeder`.
- The classes are package-private, so their tests live in `com.finovago.p2p.devseed` rather than `unit/`/`integration/`. `DevDataSeederIntegrationTest` wipes the database in `@AfterAll`: it leaves `api_keys`/`gift_card_hold` rows that other classes' `setUp()` don't clean, which would break their merchant delete (see the cleanup-order note under Testing Strategy).

## 📝 Git Commits
- Write commit messages like a human, not a report: short sentences, no filler.
- Use clear, terse bullet points (dashes) for multi-line messages.
- No long prose, no restating the diff line by line.
- **Keep history atomic and logical** — one commit per independent concern, not one commit per work session. Before committing multi-part work, split it: each commit should be independently revertible and independently reviewable. Concretely, put in **separate commits**:
  - An additive/reversible change vs. a destructive/irreversible one (e.g. adding a new table vs. `DROP COLUMN`) — reverting the feature must never require fighting a dropped column too.
  - A backwards-compatible change vs. a breaking one (e.g. a new endpoint vs. an existing endpoint's response shape changing) — breaking changes should be easy to spot in the log, not buried inside a bigger feature commit.
  - Unrelated fixes found along the way (a copy-paste error message, a missing Swagger route, an actual bug with a migration) — each should be revertible/bisectable on its own; a real bug fix with a schema migration especially should never share a commit with cosmetic tweaks.
  - A schema/migration change vs. the application code that merely uses it, when the migration is conditioned on external state (e.g. "only once prod has no real data") — keep it separable so it isn't accidentally shipped early.
  - When you're not sure whether two changes belong together, explain the reasoning (convention/practice being applied, e.g. "destructive migrations get their own commit so they're independently revertible") before committing, so the user can weigh in — don't just silently bundle everything into one commit at the end of a session.

## ⛔ DO NOT
- Modify files in `src/main/resources/db/migration/` directly
- Commit `.env` or JWT_SECRET_KEY
- Push to main without tests passing
- Use default admin password in production (change it!)