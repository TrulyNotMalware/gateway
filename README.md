# API Gateway Service

## Features

- **Blacklist Filtering**: Block requests by IP, user ID or API key, managed
  through an opt-in admin endpoint on the management port. An API key entry is
  checked only for keys listed in `allowedApiKeys` and only when the client sends
  the key — omitting the header bypasses it, so it is not a revocation mechanism
- **Redis Integration**: Support for both Redis cluster and standalone configurations
- **Reactive Programming**: Built with Spring WebFlux and Kotlin Coroutines
- **Kubernetes Ready**: Includes deployment configurations for Kubernetes

## Requirements

- JDK 25 (Eclipse Temurin — the Gradle toolchain pins both version and vendor)
- Kotlin 2.4.21
- Spring Boot 4.2.0 / Spring Cloud 2026.0.0
- Gradle 9.9.3 (use the bundled wrapper)
- Redis (optional, can run in-memory mode)

## Configuration

The gateway supports different Redis configurations:

### Redis Standalone

```yaml
app:
  config:
    redis:
      mode: standalone
      password: your-password-here
      host: 127.0.0.1
      port: 6379
```

### Redis Cluster
```yaml
app:
  config:
    redis:
      mode: cluster
      cluster:
        nodes:
          - redis://redis-node-0:6379
          - redis://redis-node-1:6379
          - redis://redis-node-2:6379
      password: your-password-here
```

### In-Memory Mode (No Redis)
```yaml
app:
  config:
    redis:
      mode: none
```

## Building and Running

### Build with Gradle

```bash
./gradlew build
```

### Run Locally

```bash
./gradlew bootRun --args='--spring.profiles.active=local'
```

### Docker

```bash
# Build Docker image
docker build -t gateway:latest .

# Run Docker container
docker run -p 8080:8080 gateway:latest
```

### Kubernetes

Deployment files are available in `src/main/resources/k8s/`.

```bash
kubectl apply -f src/main/resources/k8s/deployment.yaml
kubectl apply -f src/main/resources/k8s/service.yaml
# Default-deny ingress/egress. NOTE: NetworkPolicy is only enforced if the cluster
# CNI supports it (Calico/Cilium); on a plain flannel cluster it is a no-op.
kubectl apply -f src/main/resources/k8s/networkpolicy.yaml
```

## Security Policy

Defaults live in `AppConfig.Security` (Kotlin) and can be overridden via env
(`APP_CONFIG_SECURITY_*`) — typically through `src/main/resources/k8s/configmap.yaml`.

### RateLimit thresholds

| Key | Default | Notes |
|---|---|---|
| `ipMaxRequests` | 1000 / 60s | per source IP |
| `userMaxRequests` | 500 / 60s | per authenticated user |
| `endpointMaxRequests` | 100 / 60s | per (endpoint, identifier) |
| `loginMaxRequests` | 10 / 60s | dedicated tight limit for the `loginPaths` (`/v1/auth/login`, `/v1/files/auth/login`) — pre-auth, IP-keyed |
| `apiKeyMaxRequests` | 1000 / 60s | per API key, **only** for keys listed in `allowedApiKeys` (empty by default = dimension off) |
| `windowSeconds` | 60 | fixed window for all counters (Lua INCRBY + EXPIRE on first hit — a burst can straddle a window boundary and briefly allow up to 2× the limit) |

`RateLimitService.checkMultipleRateLimits` runs IP/user/endpoint checks
in parallel and applies the **tightest** remaining quota. The endpoint key's
identifier falls back `userId → ip → "anonymous"`, so anonymous traffic is
still partitioned by IP (one bot cannot exhaust the quota for other visitors).
The login and API-key limits are evaluated alongside it and combined the same
way, so an extra dimension can only tighten the outcome, never loosen it.

`X-API-Key` is still stripped by `TrustHeaderStripFilter` before the request
reaches a backend, but the filter captures the inbound value into an exchange
attribute first so `SecurityFilter` can count it. Only keys listed in
`allowedApiKeys` are counted — an unrecognised value is ignored rather than
given a bucket of its own, since a client rotating random keys would otherwise
mint a fresh counter on every request. With the list empty (the default) the
dimension is inert.

Tune from real traffic by uncommenting the keys in
`src/main/resources/k8s/configmap.yaml`; no code change required.

### Redis failure policy (`redisFailureMode`)

When the Redis `INCRBY` call fails, `ReactiveRedissonClientModule.increment`
dispatches by the configured mode:

| Mode | Behaviour on Redis failure | When to pick it |
|---|---|---|
| `FAIL_OPEN` | `increment` returns `0L`; RateLimit treats request as allowed | Read-heavy public traffic, RateLimit is an *additional* protection layer |
| `FAIL_CLOSED` | `increment` returns `Long.MAX_VALUE`; every request rejected (429) | Backend protection is more important than availability |
| `HYBRID_IN_MEMORY` (default) | Falls back to a per-pod `InMemoryRateLimitFallback` (ConcurrentHashMap, same window semantics) | Want some throttle during Redis outages, accepting per-pod split state (effective limit × replica count) |

**Default rationale (`HYBRID_IN_MEMORY`):** a Redis outage still leaves some
throttling in place (per-pod counters), bounding the blast radius instead of
removing protection entirely.

> ⚠️ **Blacklist is NOT independent of Redis.** Blacklist entries live in Redis
> too, and the in-memory fallback covers **only** the rate-limit counters — it
> does **not** back the blacklist. On a Redis outage the blacklist lookup fails
> and the security check follows the failure stance: `FAIL_CLOSED` refuses the
> request (429 `RATE_LIMITED`), while `FAIL_OPEN` and `HYBRID_IN_MEMORY` let it
> through without a blacklist check. This is another reason to avoid
> `FAIL_OPEN`: with it, *both* rate-limiting and blacklisting are off during an
> outage.

Switch stance with `APP_CONFIG_SECURITY_REDIS_FAILURE_MODE: "FAIL_CLOSED"` (or
`HYBRID_IN_MEMORY`) in the ConfigMap — no code change.

### Blacklist admin endpoint

Entries are managed through an actuator endpoint on the management port
(8081), never the public one:

```
GET    /actuator/blacklist                       # counts + entries for every type
GET    /actuator/blacklist/{type}                # entries of one type (IP | USER | API_KEY)
GET    /actuator/blacklist/{type}/{value}        # is this value blacklisted?
GET    /actuator/blacklist/{type}?value={value}  # the same, for any value
POST   /actuator/blacklist                       # {"type","value","reason","ttlSeconds","replace"}
DELETE /actuator/blacklist/{type}/{value}
DELETE /actuator/blacklist/{type}?value={value}
```

The management port has **no authentication**; only
`src/main/resources/k8s/networkpolicy.yaml` restricts it. The endpoint is
therefore off by default and registers only when
`APP_CONFIG_BLACKLIST_ADMIN_ENABLED: "true"` is set (and `blacklist` is in the
actuator exposure list, which prod already has). Turn it on only where the CNI
enforces NetworkPolicy. Every change is written to the `AUDIT` logger as a
`decision=BLACKLIST_*` line (without a caller identity — the port is
unauthenticated); listings use SCAN, never `KEYS`, and return at most
`admin-list-limit` entries per type. IPs are stored in `InetAddress.hostAddress`
form (IPv6 uncompressed: `2001:db8:0:0:0:0:0:1`), the form the filter compares
against; write hand-made `blacklist:ip:*` keys the same way. API keys are stored
as their SHA-256 digest under `blacklist:api_key_sha256:` and shown only as
`sha256:<digest>`. Entries under the old `blacklist:api_key:` prefix (plaintext
keys) are no longer enforced or listed; delete them with `redis-cli`. A stored
value that is not JSON (written with a plain `redis-cli SET`) is listed without
a reason. `ttlSeconds` must be omitted (no expiry) or within one year.

Adding a value that is already blacklisted answers 409 with the existing entry;
send `"replace": true` to overwrite it. A rejected request answers 400 and a
Redis failure 503. Use `?value=` for a value the path cannot carry, such as a
base64 API key starting with `/` or containing `//`. URL-encode it
(`curl -G --data-urlencode value=...`): an unencoded `+` decodes to a space, and
such a request is refused with 400. The local
profile serves this endpoint on 8080 with no management port.

### Security metrics

Scraped from `:8081/actuator/prometheus`:

| Meter | Tags | Meaning |
|---|---|---|
| `gateway.security.blocks` | `reason` | Requests refused (`BLACKLISTED`, `RATE_LIMITED`, `ACCESS_DENIED`); under `FAIL_CLOSED` a failed check is also counted as `RATE_LIMITED` |
| `gateway.security.check.failures` | `kind`, `failureMode`, `outcome` | The check timed out or threw and the failure stance decided |
| `gateway.security.check.duration` | `outcome` | Time spent in the blacklist + rate-limit check alone |
| `gateway.redis.operation.failures` | `operation`, `failureMode` | Redis calls that fell back — the only signal that `HYBRID_IN_MEMORY` is absorbing an outage |

**Slow Redis (timeout) edge case**: when Redis stalls past
`security.timeoutMs`, the parallel security check is cancelled *before* the
per-call dispatch fires, so the in-memory fallback is never consulted. The
timeout handler honours the mode: `FAIL_OPEN` / `HYBRID_IN_MEMORY` allow the
request (HYBRID's intent is "throttle when Redis is unreachable", not "deny on
slow Redis"); `FAIL_CLOSED` blocks with `RATE_LIMITED`. Without this wiring
`FAIL_CLOSED` would silently degrade to fail-open on slow Redis.
