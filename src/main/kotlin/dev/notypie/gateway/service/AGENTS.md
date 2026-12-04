<!-- Parent: ../AGENTS.md -->
<!-- Generated: 2026-08-25 | Updated: 2026-08-25 -->

# service

## Purpose
The two decision services `SecurityFilter` consults. Both are thin, stateless `@Service` beans over
`RedisModule` — all storage semantics (atomicity, TTL, failure stance) live in `../modules/redis/`.

## Key Files

| File | Description |
|------|-------------|
| `BlacklistService.kt` | IP / user / API-key blacklist reads and writes; `BlacklistType` enum |
| `RateLimitService.kt` | Fixed-window counters per IP, user, endpoint, and login path; `RateLimitResult` and `RateLimitConfig` data classes |

## For AI Agents

### Key namespaces
Prefixes are `const` in each service's companion. Changing one orphans every live counter, so treat
them as a wire format:

| Prefix | Written by |
|--------|-----------|
| `blacklist:ip:` / `blacklist:user:` / `blacklist:api_key:` | `BlacklistService` |
| `rate_limit:ip:` / `rate_limit:user:` | `RateLimitService` |
| `rate_limit:endpoint:<endpoint>:<identifier>` | `checkEndpointRateLimit` — identifier is `userId ?: ip ?: "anonymous"` |
| `rate_limit:login:<ip>` | `checkLoginRateLimit` — its own prefix so it never collides with the generic IP counter |
| `rate_limit:api_key:<key>` | `checkApiKeyRateLimit` — only reached for keys in `security.allowedApiKeys` |

### Working In This Directory
- `checkMultipleRateLimits` fans out with `async` + `awaitAll` and folds the results with
  `RateLimitResult.tighter`: a denial wins, otherwise the smallest `remaining`. It used to pick by
  `remaining` alone and left denials to `SecurityFilter`, but the filter only sees the one result
  returned here — an allowed dimension at exactly its limit (`remaining == 0`) tied with an exceeded
  one and let the request through. `SecurityFilter` combines the login and API-key results with the
  same function.
- `isAnyBlacklisted` checks IP and (when present) user concurrently and short-circuits on any hit.
  With no checks queued it returns `false`.
- `checkRateLimit` increments **then** reads TTL — two round trips. Every counter dimension costs
  two Redis calls per request; adding a dimension is not free.
- The blacklist finally has a write path: `../endpoints/BlacklistEndpoint` calls `add`, `remove`
  and `list` on the management port. Before that, the `add*` methods had no caller anywhere in the
  application and entries could only be created by writing Redis keys by hand.
- `listing` (and `list`) is SCAN-backed via `RedisModule.scanKeys` and returns at most
  `MAX_LIST_LIMIT` (500) entries; it asks for one extra key so `truncated` means "more exist".
  **Never call it from the request path** — it walks the keyspace.
- `isAnyBlacklisted(ip, userId, apiKey)` covers all three types. The `apiKey` argument **must**
  already be allowlist-validated by the caller — `SecurityFilter` passes the value it filtered
  through `security.allowedApiKeys`, never the raw header, so an arbitrary client string cannot
  drive Redis lookups. An earlier revision omitted this dimension entirely, which let the admin
  endpoint store `API_KEY` entries that were silently never enforced.
- An `API_KEY` entry only affects clients that **choose to send** the key: the key grants nothing
  (it is stripped before backends and can only tighten the rate limit), so a blacklisted holder
  passes by omitting the header. It is not a revocation mechanism, and while
  `security.allowedApiKeys` is empty (the default) API_KEY entries are never consulted.

### Testing Requirements
`BlacklistServiceSpec` and `RateLimitServiceSpec` construct the real service over a fresh
`InMemoryModule` per case — no mocking of `RedisModule`. Follow that pattern so window and TTL
behaviour is actually exercised.

## Dependencies

### Internal
- `../modules/redis/RedisModule` — the only storage dependency
- Consumed by `../filters/global/SecurityFilter`

### External
- `kotlinx-coroutines-core` — `async` / `awaitAll` / `coroutineScope`

<!-- MANUAL: -->
