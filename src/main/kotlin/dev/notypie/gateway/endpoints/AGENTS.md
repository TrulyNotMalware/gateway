<!-- Parent: ../AGENTS.md -->
<!-- Generated: 2026-08-26 | Updated: 2026-08-26 -->

# endpoints

## Purpose
Actuator endpoints served on the **management port (8081)**, not the public port. Anything here
is operator-facing tooling, never part of the request path.

## Key Files

| File | Description |
|------|-------------|
| `BlacklistEndpoint.kt` | `@Endpoint(id = "blacklist")` — list / check / add / remove blacklist entries |

## For AI Agents

### Why an actuator endpoint and not a `@RestController`
A controller is published on the public port (8080). Actuator endpoints bind to
`management.server.port` when it is set — prod sets 8081, and `k8s/networkpolicy.yaml` only admits
traffic to 8081 from the `monitoring` namespace. In prod that port separation is the entire access
control story — put nothing here that would be unsafe for a `monitoring`-namespace workload to call.
The local profile sets no management port and enables the endpoint, so locally it is served on 8080
with no access control at all (`/actuator/**` is permitted).

### Three gates, all required
1. `app.config.blacklist.admin-enabled=true` — `@ConditionalOnProperty`, default **false**, so the
   bean does not even register otherwise
2. `blacklist` present in `management.endpoints.web.exposure.include`
3. the NetworkPolicy actually being enforced (needs a CNI that supports it — plain flannel is a
   no-op, and then 8081 is open to the cluster)

Keep the default off. The management port has no authentication.

### Working In This Directory
- Operations return `Mono` built with `mono { }` — actuator supports reactive return types, and
  `BlacklistService` is `suspend`.
- Use `@Endpoint` + `@ReadOperation`/`@WriteOperation`/`@DeleteOperation`. `@RestControllerEndpoint`
  still exists in Spring Boot 4 but is deprecated; do not reach for it.
- `@WriteOperation` parameters come from the JSON request body; `@DeleteOperation` and path-scoped
  reads use `@Selector`. A `@DeleteOperation` cannot take a body.
- An unknown blacklist type returns a body listing the supported values rather than throwing —
  an operator typo should not read as a server fault.
- `check` and `remove` take `/{type}/{value}` as **one** `Match.ALL_REMAINING` selector and split
  it themselves (first segment = type, the rest rejoined with `/`). A base64 API key can contain a
  slash, so the value needs a catch-all — but do not put it behind a separate `@Selector type`:
  Boot 4.2 fills an `ALL_REMAINING` argument from the first *variable* segment of the pattern
  (`PathPattern.extractPathWithinPattern`), so with `/{type}/{*value}` the value arrived as
  `IP/127.0.0.1` and every HTTP lookup and delete missed the stored key while the unit spec, which
  calls the methods directly, passed. `GatewayApplicationSpec` pins this through the real mapping.
- **Everything caller-supplied is encoded before it reaches the AUDIT log** (`forLog`: `%`, `=`,
  `"`, `\`, whitespace, control and format characters such as U+202E percent-encoded as UTF-8,
  length bounded), so the logged value
  can be decoded back to exactly what was stored. Text echoed in a JSON response goes through
  `forResponse` instead (length bound only), so the operator sees what they sent. The log is line-oriented and parsed downstream, so a
  newline in a submitted value would otherwise forge whole audit records — and this port has no
  caller authentication, so "the caller is trusted" is not available as an argument.
- A value made only of whitespace, control or format characters (a zero-width space) is refused as
  blank, and such a reason falls back to `manual`: `isBlank()` alone lets them through.
- `value` and `reason` are length-capped (`MAX_VALUE_LENGTH`, `MAX_REASON_LENGTH`) before any
  write. That bounds each entry, not their number: an unauthenticated caller can still add many
  distinct entries without a TTL.
- `add` refuses what it could not undo or would store wrongly: `ttlSeconds` outside
  `null | 1..MAX_TTL_SECONDS` (Redis rejects ≤0 while the in-memory store made it permanent), an
  IP-typed value that is not a dotted-quad or IPv6 literal (`InetAddress.ofLiteral`, no DNS; short
  forms such as `127.1` are refused), and a value `GET`/`DELETE` could never address: an empty, `.`
  or `..` segment, a control character, U+2028/U+2029, or `; % ? # \`. Boot drops empty segments;
  Spring Security's `StrictServerWebExchangeFirewall` rejects `;`, encoded `%`, `\`, NUL/CR/LF,
  U+2028/U+2029 and dot segments; other control characters are refused as a precaution, and `? #`
  because an unencoded one ends the path. A standard-base64 API key that starts with
  `/` or contains `//` therefore cannot be blacklisted through this endpoint, and neither can an
  IPv6 peer with a zone id (`fe80::1%1`). IPs are stored and looked up in `InetAddress.hostAddress`
  form (IPv6 uncompressed: `2001:db8:0:0:0:0:0:1`), the form `SecurityFilter` compares against.
- `check` answers whether `SecurityFilter` would block the value, so it looks only at the
  `hostAddress` form. `remove` deletes the value exactly as given first, so an entry written into
  Redis by hand in another form (`2001:db8::1`, `10.0.0.0/8`, `unknown`) can still be removed; only
  when that key is absent does it try the `hostAddress` form. That fallback also catches other
  spellings of the same address (`010.0.0.1`, `::ffff:10.0.0.1` → `10.0.0.1`). It never deletes both: a junk key like
  `010.000.000.001` would otherwise take the live `10.0.0.1` entry with it. The response `value` and
  the audit line's `value=` name the key actually removed (`requested=` is what the caller sent). A
  short form such as `127.1` is not normalised, so `DELETE /IP/127.1` targets only that literal key.
- A failed scan surfaces as an `error` field, never as `count: 0` — see `listingFor`.
- Every mutation writes a `decision=BLACKLIST_ADD` / `BLACKLIST_REMOVE` line to the `AUDIT`
  logger. Preserve that: it is the only record of what changed. It cannot say *who* — the port
  is unauthenticated and the line carries no caller identity.

### Testing Requirements
`BlacklistEndpointSpec` calls the operations directly against a real `BlacklistService` over
`InMemoryModule` — no Spring context, no HTTP. New operations need a case covering the happy
path and the bad-input path.

## Dependencies

### Internal
- `../service/BlacklistService` — all reads and writes
- `../configurations/AppConfig` — `blacklist.adminEnabled`, `blacklist.adminListLimit`

### External
- `spring-boot-actuator` endpoint annotations
- `kotlinx-coroutines-reactor` — `mono { }`

<!-- MANUAL: -->
