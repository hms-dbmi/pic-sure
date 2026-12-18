# PIC-SURE Audit Logging Service

A lightweight Java microservice that receives audit events via HTTP, enriches them with JWT claims and platform metadata, and outputs flat structured JSON log lines to stdout and a rolling log file. Designed to run as a Docker container on an internal network behind a reverse proxy.

## Overview

```
Calling Service ──POST /audit──> Audit Logging Service ──JSON──> stdout & Log File ──> Splunk / ELK / etc.
```

The service is intentionally simple: it receives, checks, enriches, and emits. It does not store data, manage state, or verify JWT signatures; the sender reports whether it verified the token (see [Identity](#identity)). Log shipping to your SIEM is handled at the infrastructure layer.

## Quick Start

### Docker Compose (recommended)

```bash
docker compose up --build
```

This starts the service on port 8080 with a development API key. Test it:

```bash
# Health check (no auth required)
curl http://localhost:8080/health

# Send an audit event
curl -X POST http://localhost:8080/audit \
  -H "X-API-Key: dev-api-key-change-me" \
  -H "Content-Type: application/json" \
  -d '{"event_type": "QUERY", "action": "execute"}'
```

### Local Development

Requires Java 25 and Maven 3.9+.

```bash
# Build and run tests
mvn clean package

# Run directly
LOGGING_API_KEY=my-secret-key java -jar target/pic-sure-logging-3.0.0.jar
```

## API

### POST /audit

Accepts an audit event, enriches it with JWT claims and platform config, and submits it to Logback for routing to stdout and the audit log file.

**Headers:**

| Header | Required | Description |
|---|---|---|
| `X-API-Key` | Yes | Must match the configured `LOGGING_API_KEY` |
| `Content-Type` | No | Optional for valid JSON; `application/json` is recommended |
| `Authorization` | No | `Bearer <jwt>` -- claims are extracted and included in the log, as governed by `X-Audit-Identity` |
| `X-Request-Id` | No | Fallback request ID if not provided in the body |
| `X-Audit-Identity` | No | The sender's verdict on the token: `verified`, `signed`, `rejected`, `unverified`, `anonymous` or `withheld`. See [Identity](#identity) |

**Request body:**

```json
{
  "event_type": "QUERY",
  "action": "execute",
  "client_type": "web",
  "request": {
    "request_id": "abc-123",
    "method": "POST",
    "url": "/api/query",
    "query_string": "limit=10",
    "src_ip": "192.168.1.1",
    "dest_ip": "10.0.0.5",
    "dest_port": 8443,
    "http_user_agent": "Mozilla/5.0",
    "http_content_type": "application/json",
    "status": 200,
    "bytes": 1024,
    "duration": 150,
    "referrer": "https://example.com"
  },
  "metadata": {
    "queryId": "b93bbc83-19f6-478b-9e97-1b6dbe165a00",
    "dataset": "phs000001"
  },
  "error": {
    "origin": "psama",
    "message": "Internal error"
  }
}
```

All fields are optional, including `event_type` (a missing one is written as `UNKNOWN`). Unknown fields are silently ignored.

### Field checks

Senders copy client-controlled values (headers such as `User-Agent`, `X-Session-Id` and `X-Client-Type`) into events, so a value that fails its check is replaced or dropped and the event is still written. The output field's name is added to `invalid_fields`, and for scalar values the original, cut to 256 characters, goes in `invalid_values` (with any control, line-separator or bidi characters written as `\uXXXX` text). Null or blank optional values are treated as absent and not flagged.

| Field | Check | On failure |
|---|---|---|
| `event_type` | `^[A-Z][A-Z0-9_]{0,31}$` | `INVALID`; missing or blank: `UNKNOWN` |
| `action` | `^[A-Za-z][A-Za-z0-9_-]*(\.[A-Za-z0-9_-]+)*$`, at most 64 characters | dropped |
| `client_type` | `^[a-z][a-z0-9-]{0,31}$` | dropped |
| `caller` | `^[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}$` | dropped |
| `session_id` | `^[A-Za-z0-9_.:-]{1,128}$` | dropped |
| `request.method` | `^[A-Z]{3,10}$` | dropped |
| `request.src_ip`, `request.dest_ip` | dotted-quad IPv4 or IPv6 literal (no names, zone IDs or brackets) | dropped |
| `request.status` / `dest_port` / `bytes` / `duration` | 100-599 / 0-65535 / at least 0 / at least 0 | dropped |
| `request.request_id`, `url`, `query_string`, `referrer`, `http_user_agent`, `http_content_type`, and `metadata.client_type_claimed` | control, line-separator and bidi characters are stripped; cut to 2000 characters | cleaned in place; flagged only if characters were stripped, not for truncation alone |
| `metadata` / `error` | at most 50 / 20 top-level keys; strings at any depth at most 10,240 characters | extra keys dropped, long strings cut, field flagged (no `invalid_values` entry) |

`metadata.session_id` has no special meaning: it stays in `metadata` and is never used as the top-level `session_id`.

**Responses:**

| Status | Condition |
|---|---|
| `202 Accepted` | Event assembled and submitted to Logback; durable file writing and downstream shipping are not guaranteed |
| `400 Bad Request` | Invalid JSON, a body that is not a JSON object, nesting deeper than 10 levels, or a value of the wrong JSON type (for example a non-numeric or out-of-range-for-its-type `request.status`). Values that fail the [field checks](#field-checks) never cause a 400 |
| `401 Unauthorized` | Missing or invalid API key |
| `413 Content Too Large` | Request body exceeds 1 MiB (1,048,576 bytes) |
| `500 Internal Server Error` | The event could not be assembled or submitted. The Javalin version returned 202 here. The shared logging client sends asynchronously, logs a warning on any non-2xx response, and does not retry |

### GET /health

No authentication required. Returns `200 OK`:

```json
{"status": "healthy"}
```

## Output Format

Each audit event produces a single JSON line on both stdout and the rolling audit log file:

```json
{
  "_time": "2025-01-15T14:30:00.123456Z",
  "event_type": "QUERY",
  "action": "execute",
  "client_type": "web",
  "subject": "user123",
  "user_email": "user@example.com",
  "user_name": "Jane Doe",
  "roles": ["ADMIN", "USER"],
  "logged_in": true,
  "identity_status": "verified",
  "app": "pic-sure",
  "platform": "avillach-lab",
  "environment": "production",
  "hostname": "audit-svc-7f8b9c",
  "request_id": "abc-123",
  "method": "POST",
  "url": "/api/query",
  "query_string": "limit=10",
  "src_ip": "192.168.1.1",
  "dest_ip": "10.0.0.5",
  "dest_port": 8443,
  "http_user_agent": "Mozilla/5.0",
  "http_content_type": "application/json",
  "status": 200,
  "bytes": 1024,
  "duration": 150,
  "referrer": "https://example.com",
  "metadata": {"queryId": "b93bbc83-19f6-478b-9e97-1b6dbe165a00", "dataset": "phs000001"},
  "error": {"code": "500", "message": "Internal error"},
  "invalid_fields": ["caller"],
  "invalid_values": {"caller": "bad;value"}
}
```

**Key behaviors:**
- Null/missing fields are omitted entirely
- `metadata` and `error` are only included when non-empty
- `logged_in` is always present: `true` when user fields from the token were written, `false` otherwise
- `identity_status` and `claimed_identity` follow the [identity rules](#identity)
- `nih_ico` and `cadr_name` follow `hostname` when `NIH_ICO` and `CADR_NAME` are configured (see [Configuration](#configuration))
- `invalid_fields` and `invalid_values` appear only when a [field check](#field-checks) failed
- `_time` is generated server-side in ISO-8601 format
- Request fields are flattened to the top level (not nested under `request`)
- Operational/application logs go to stderr as plain text, keeping stdout clean for log shippers

## Configuration

All configuration is via environment variables.

| Variable | Required | Default | Description |
|---|---|---|---|
| `LOGGING_API_KEY` | **Yes** | -- | API key for `X-API-Key` authentication |
| `APP` | No | `unknown` | Application name included in log output |
| `PLATFORM` | No | `unknown` | Platform identifier included in log output |
| `ENVIRONMENT` | No | `unknown` | Deployment environment (e.g., `production`, `staging`) |
| `HOSTNAME` | No | System hostname | Container hostname (auto-set by Docker) |
| `NIH_ICO` | No | None | NIH institute or center that owns the deployment (e.g., `NHLBI`), written to every record as `nih_ico` |
| `CADR_NAME` | No | None | Name of the controlled-access data repository (e.g., `BDC - BioData Catalyst`), written to every record as `cadr_name` |
| `PORT` | No | `8080` | HTTP listen port |
| `ALLOWED_ORIGIN` | No | `*` | CORS allowed origin (`*` for any) |
| `LOG_DIR` | No | `logs` | Directory for rolling log files (`audit.log`, `app.log`) |
| `JWT_CLAIM_MAPPING` | No | See below | JSON object mapping JWT claims to output field names |
| `PICSURE_ACTUATOR_EXPOSURE` | No | `none` | Comma-separated Actuator endpoint IDs to expose, such as `health,prometheus` |
| `PICSURE_ACTUATOR_DETAILS` | No | `never` | Actuator health detail policy (`never`, `when-authorized`, or `always`) |

`NIH_ICO` and `CADR_NAME` describe the deployment, not the caller. When one is set and not blank, every audit record carries the field after `hostname`, including records for requests with no token, and the configured value replaces a token claim mapped to the same field. When one is unset or blank the service adds nothing: the field appears only if a token claim supplies it, in the position of the other claims.

**Startup validation:** The service fails fast with a clear error message if `LOGGING_API_KEY` is missing, `PORT` is not a valid integer in range 1-65535, or `JWT_CLAIM_MAPPING` is invalid. Mapping input claims and output fields must be non-blank, output fields must be unique and non-reserved, and `logged_in` is reserved as both an input claim and an output field.

Actuator endpoints are disabled by default. Any endpoints enabled through `PICSURE_ACTUATOR_EXPOSURE` are unauthenticated because this service does not configure Spring Security. The gateway routes `/logging/**` as a public prefix with no token check, so enabling an endpoint here also makes `/logging/actuator/*` reachable from outside. Before enabling any endpoint, move management to a port the gateway does not publish or add authentication.

## Identity

The service decodes JWTs from the `Authorization: Bearer <token>` header but **does not verify signatures**. The sender, which holds the logging API key, says what it verified in `X-Audit-Identity`, and that decides where the claims go:

| `X-Audit-Identity` | Claims | `logged_in` | `identity_status` |
|---|---|---|---|
| `verified` or `signed` | top-level user fields | `true` if the token decodes | the header value |
| `rejected` or `unverified` | nested under `claimed_identity`, never top-level | `false` | the header value |
| `anonymous` or `withheld` | not decoded | `false` | the header value |
| absent, `client_type=frontend` | as `unverified` | `false` | `unverified` |
| absent, any other `client_type` | top-level user fields (senders that predate the header) | `true` if the token decodes | omitted |
| any other value | as `unverified`; `identity_status` is added to `invalid_fields` | `false` | `unverified` |

`verified` means the sender authenticated the request, session included. `signed` means only that PSAMA issued the token for this user, whatever its expiry or session state. `rejected` means the token's signature failed, so its claims are kept for investigation but never trusted. The frontend's log proxy sends `signed`, `rejected`, `unverified`, `anonymous`, or `withheld` for a PIC-SURE API or open-access key. Backend services send `verified` for authenticated requests. The gateway sends `signed` when PSAMA confirmed the signature but refused the request (an expired token, an ended session, an unknown user or an access rule) and `rejected` when the signature failed. Other requests with a token are `unverified`. A service that deliberately holds back a credential sends `withheld` without the token: HPDS, whose callers present service credentials rather than the user's token, and any service handed an API or open-access key. An event with no token at all carries no header.

The header-absent `client_type=frontend` rule only labels events from an older frontend honestly. `client_type` comes from the event body, so it protects nothing if the frontend proxy passes the browser's body through; only a proxy that sets `client_type` and `X-Audit-Identity` itself does.

## JWT Claim Extraction

### Configurable Claim Mapping

The `JWT_CLAIM_MAPPING` environment variable controls which JWT claims are extracted and what they're named in the output. It's a JSON object where keys are JWT claim names and values are output field names:

```bash
JWT_CLAIM_MAPPING='{"sub":"subject","email":"user_email","name":"user_name","roles":"roles"}'
```

**Default mapping** (used when `JWT_CLAIM_MAPPING` is not set):

| JWT Claim | Output Field |
|---|---|
| `sub` | `subject` |
| `email` | `user_email` |
| `name` | `user_name` |
| `userid` | `user_id` |
| `preferred_username` | `preferred_username` |
| `org` | `user_org` |
| `country_name` | `user_country_name` |
| `nih_ico` | `nih_ico` |
| `era_commons_id` | `eRA_commons_id` |
| `txn` | `txn` |
| `user_permission_group` | `user_permission_group` |
| `uuid` | `uuid` |
| `roles` | `roles` |
| `idp` | `user_id_provider` |
| `cadr_name` | `cadr_name` |

There is no `session_id` or `logged_in` entry: `session_id` is read from the request
body, and canonical `logged_in` is emitted unconditionally by `JwtDecodeService`.
Custom mappings cannot use `logged_in` as either an input claim or an output field.

Setting `JWT_CLAIM_MAPPING` replaces the default mapping entirely, so a custom mapping has to list `txn` and `era_commons_id` itself to keep those fields in the output.

### Type Handling

- **`roles`** -- If the JWT claim is a JSON array, it is preserved as a list (e.g., `["ADMIN", "USER"]`), not flattened to a comma-separated string
- **`logged_in`** -- Canonical boolean generated by the service (`true` when the decoded claims were written as user fields, otherwise `false`)
- **All other claims** -- Extracted as strings
- **Missing claims** -- Omitted from output (no nulls)

### No JWT Present

When no `Authorization` header is provided, the header is blank, or only the `Bearer` prefix is present, the output includes `"logged_in": false` and no other user fields without logging a warning. Malformed or oversized tokens also degrade to `"logged_in": false`, but log a warning to stderr. JWT decoding never causes the audit request to fail.

## Request ID

The service does not generate request IDs. It accepts them from:

1. The `request.request_id` field in the POST body (takes priority)
2. The `X-Request-Id` HTTP header (fallback)

If neither is present, the field is omitted from the output. Request IDs are expected to be generated by the reverse proxy or calling service.

## Architecture

```
PIC-SURE-Logging/
├── pom.xml                          # Maven build, Java 25, Spring Boot 3.5.16, executable jar
├── Dockerfile                       # Single-stage: amazoncorretto:25 runtime
├── docker-compose.yml               # Local development
└── src/main/java/edu/harvard/dbmi/avillach/logging/
    ├── LoggingServiceApplication.java  # @SpringBootApplication entry point
    ├── config/
    │   ├── LoggingProperties.java      # @ConfigurationProperties, fail-fast validation
    │   ├── JwtClaimMappingConverter.java # JWT_CLAIM_MAPPING parsing + default map
    │   ├── BeanConfig.java             # Service beans
    │   ├── WebConfig.java              # CORS
    │   └── FilterConfig.java           # Filter registrations and ordering
    ├── filter/
    │   ├── ApiKeyAuthFilter.java       # Constant-time API key comparison -> 401
    │   └── RequestSizeLimitFilter.java # 1MB body cap -> 413
    ├── web/
    │   ├── AuditController.java        # POST /audit -> 202
    │   ├── HealthController.java       # GET /health -> 200/503
    │   └── ApiExceptionHandler.java    # 400 / 500
    ├── model/                          # AuditEvent, RequestInfo
    └── service/
        ├── AuditLogService.java        # Core logic: assemble fields, gate identity, submit to Logback
        ├── EventSanitizer.java         # Per-field checks, invalid_fields / invalid_values
        ├── AuditAppenderFailureMonitor.java # Logback appender error telemetry
        ├── JwtDecodeService.java       # JWT decode with configurable claim mapping
        └── ReadinessState.java         # Readiness flag driven by lifecycle events
```

**Design decisions:**
- Spring Boot 3.5.16, no Spring Security -- the API key is a servlet filter
- Actuator is off by default (`PICSURE_ACTUATOR_EXPOSURE=none`); opted-in endpoints are unauthenticated and, through the gateway's public `/logging/**` route, internet-reachable
- No database or persistent state -- pure log enrichment and forwarding
- JWT decode-only (no verification) -- trusts the sender's `X-Audit-Identity` verdict
- Constant-time API key comparison via `MessageDigest.isEqual()` to prevent timing attacks
- Synchronous assembly/submission failures return a sanitized `500`; appender failures reported internally by Logback cannot change the response
- `spring.main.banner-mode: off` keeps stdout a pure JSON stream for log shippers

## Logging Architecture

The service uses two separate log channels, each writing to both a console stream and an async rolling file:

| Channel | Console | File | Format | Content |
|---|---|---|---|---|
| `AUDIT` logger | stdout | `${LOG_DIR}/audit.log` | Structured JSON (LogstashEncoder) | Audit event lines |
| Root logger | stderr | `${LOG_DIR}/app.log` | Plain text | Application/operational logs |

File appenders use `SizeAndTimeBasedRollingPolicy` (rotates daily and at 50 MB, 30-day retention, 1 GB total cap for audit / 500 MB for app) and are wrapped in bounded async appenders. Audit file writes apply backpressure when the 1024-entry queue fills (`neverBlock=false`, `discardingThreshold=0`), while application logging remains non-blocking and best-effort (`neverBlock=true`).

This separation allows log shippers to capture clean JSON from stdout while operational noise goes to stderr. The rolling files provide a local fallback when stdout-based shipping is unavailable.

## Metrics

The following Micrometer counters are registered at startup. Do not expose the `prometheus` Actuator endpoint without the precautions described under Configuration.

| Metric | Meaning |
|---|---|
| `picsure.audit.submitted` | Events successfully assembled and submitted to Logback. This does not prove that an appender durably wrote or shipped the event. |
| `picsure.audit.submission.failed` | Synchronous exceptions during audit assembly or submission. These failures propagate as a sanitized HTTP `500`. Logback appender errors are caught internally and do not increment this counter. |
| `picsure.audit.appender.failed` | Logback `ERROR` statuses originating from `AUDIT_JSON`, `AUDIT_FILE`, or `ASYNC_AUDIT_FILE`. Logback may rate-limit repeated status reporting, so this is an alert signal rather than an exact count of lost events. |

The appender-failure listener increments its counter directly and does not write another log event, avoiding recursive Logback failures. An appender error cannot retroactively change an HTTP response, including a `202` already returned for successful submission.

## Docker

### Building

```bash
docker build -t pic-sure-logging .
```

The Dockerfile is single-stage: it copies the jar that the Maven reactor has already
built into `target/`. Its multi-architecture Corretto 25 base image is pinned by
digest, and it runs as the fixed numeric UID/GID `10001:10001`.

The container creates `/app/logs` with that ownership. The Compose file mounts a
named volume there, which inherits that ownership. When bind-mounting a host
directory instead, ensure it is writable by UID/GID `10001:10001`; Docker does not
change the ownership of bind-mounted files, and an unwritable directory leaves
`audit.log` and `app.log` empty while stdout keeps working.

### Running

```bash
docker run -d \
  -p 8080:8080 \
  -e LOGGING_API_KEY=your-secret-key \
  -e APP=pic-sure \
  -e PLATFORM=avillach-lab \
  -e ENVIRONMENT=production \
  -e NIH_ICO=NHLBI \
  -e CADR_NAME="BDC - BioData Catalyst" \
  pic-sure-logging
```

## Log Shipping

The service writes JSON to both stdout and a rolling file (`${LOG_DIR}/audit.log`). Shipping logs to your SIEM is an infrastructure concern. Common approaches:

### Docker Splunk Logging Driver

```bash
docker run -d \
  --log-driver=splunk \
  --log-opt splunk-token=YOUR_HEC_TOKEN \
  --log-opt splunk-url=https://your-splunk:8088 \
  --log-opt splunk-format=json \
  --log-opt splunk-sourcetype=audit:picsure \
  -e LOGGING_API_KEY=your-key \
  pic-sure-logging
```

### OpenTelemetry Collector

Use a `filelog` receiver to tail Docker JSON log files and forward to Splunk HEC, Elasticsearch, or any OTLP-compatible backend.

### Fluentd / Fluent Bit

Sidecar that reads Docker JSON log files and forwards to your destination. Well-documented for both Docker and Kubernetes deployments.

### Splunk Compatibility

- **`_time`** -- Recognized by Splunk as the event timestamp (configure `TIME_FORMAT = %Y-%m-%dT%H:%M:%S.%3NZ`)
- **Nested objects** (`metadata`, `error`) -- Auto-extracted via dot notation (e.g., `metadata.query_id`)
- **`hostname`** -- Does not conflict with Splunk's reserved `host` field
- **Array fields** (`roles`) -- Treated as multivalued fields, searchable with `roles=ADMIN`
- **Sourcetype** -- Use `_json` for automatic field extraction or a custom `audit:picsure`

## Development

### Prerequisites

- Java 25
- Maven 3.9+
- Docker (for container builds)

### Running Tests

```bash
mvn test
```

The test suite includes:
- **Unit tests** -- Configuration, service, and filter tests (`LoggingPropertiesTest`, `JwtDecodeServiceTest`, `AuditLogServiceTest`, `EventSanitizerTest`, `ApiKeyAuthFilterTest`, `RequestSizeLimitFilterTest`)
- **Golden output** -- `GoldenAuditOutputTest` pins the encoded JSON, including the field checks and the identity matrix
- **Integration tests** -- Controller tests and application startup (`AuditControllerTest`, `HealthControllerTest`, `LoggingServiceApplicationTest`)

Tests use a `ListAppender` on the `AUDIT` logger to capture and assert on structured log output, and a `TestJwtBuilder` helper to create JWTs signed with a test secret.

### Building the Fat JAR

```bash
mvn clean package
```

Produces `target/pic-sure-logging-3.0.0.jar` (~25 MB) containing all dependencies.

## Error Handling

| Layer | Error | Behavior |
|---|---|---|
| Startup | Missing `LOGGING_API_KEY` | Exit with clear error message |
| Startup | Invalid `PORT` | Exit with clear error message |
| Startup | Invalid `JWT_CLAIM_MAPPING` | Exit with clear error message |
| HTTP | Missing/wrong API key | `401 Unauthorized` |
| HTTP | Malformed JSON body, non-object body, or nesting over 10 levels | `400 Bad Request` with detail |
| Event | Field fails its check, or `metadata`/`error` too large | Value replaced, dropped or truncated; named in `invalid_fields`; event written |
| HTTP | Authenticated body over 1 MiB | `413 Content Too Large` |
| JWT | Missing/blank token or bare `Bearer` prefix | No warning, `logged_in: false` in output |
| JWT | Malformed or oversized token | Warning to stderr, `logged_in: false` in output |
| JWT | Missing individual claim | Omit that field |
| Audit submission | Synchronous exception during assembly or submission | Increment `picsure.audit.submission.failed`, log to stderr, return sanitized `500 Internal Server Error` |
| Audit appender | Logback reports an error from an audit appender | Increment `picsure.audit.appender.failed`; response remains based on submission and may already be `202` |
| Global | Unexpected exception | `500 Internal Server Error` |

## Deployment Requirements

This service is designed to run behind a reverse proxy on an internal network. It does **not** handle TLS or JWT verification itself.

| Requirement | Responsibility | Notes |
|---|---|---|
| **TLS termination** | Reverse proxy (e.g., Nginx, Traefik, ALB) | Service listens on plain HTTP |
| **JWT signature verification** | The sender, reported in `X-Audit-Identity` | Service decodes JWTs but does not verify signatures |
| **Request ID generation** | Reverse proxy or calling service | Service accepts `X-Request-Id` but does not generate IDs |

### Resource Recommendations

| Resource | Minimum | Recommended |
|---|---|---|
| Memory | 256 MB | 512 MB |
| CPU | 0.25 vCPU | 1 vCPU |
| Disk (logs) | 2 GB | 5 GB |

The `docker-compose.yml` binds the port to `127.0.0.1` by default, which is appropriate when the service is only accessed through a local reverse proxy. Adjust the bind address if the reverse proxy runs on a separate host.

## Security Considerations

- **API key auth** -- All `/audit` requests require a valid `X-API-Key` header. `/health` and any opted-in Actuator endpoints are unauthenticated.
- **Constant-time comparison** -- API key validation uses `MessageDigest.isEqual()` to prevent timing-based attacks.
- **No JWT verification** -- This service does not verify JWT signatures. Claims become user fields only when the sender reports `verified` or `signed` (or, for non-frontend senders, sends no verdict); otherwise they are kept apart under `claimed_identity` or not decoded.
- **Container user** -- The image runs as numeric UID/GID `10001:10001`. Any host
  directory bind-mounted at `/app/logs` must be writable by that identity.
- **Request size limit** -- HTTP request bodies are capped at 1 MB.
- **No secrets in logs** -- The raw JWT token is never written to the audit log; only extracted claims appear.

## License

Licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE) for the full text.
