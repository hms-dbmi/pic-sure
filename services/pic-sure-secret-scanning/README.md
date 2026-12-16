# PIC-SURE Secret Scanning Service

GitHub's secret scanning partner program finds PIC-SURE tokens (`picsure_…`) in public GitHub content and posts them to one URL
we register. This service receives those deliveries. It checks GitHub's signature, works out which of our token types each match
is, asks this deployment's PSAMA to revoke it (or only to look it up, when auto-revoke is off for that type), and tells the alert
recipients and, where allowed, the token's owner. It keeps no state: no database and no files, only GitHub's signing keys in
memory.

## Request flow

```
GitHub ──POST /picsure/secret-scanning──▶ ALB ─▶ httpd ─▶ gateway:8080 (public route, POST only)
                                                         │
                                                         ▼
                                           pic-sure-secret-scanning:8080  POST /
                     1 verify the ECDSA signature on the raw body (GitHub's keys, cached) ──▶ 401/503 on failure
                     2 classify each match against the token-type table: prefix, then the type's format
                     3 POST {PSAMA_URL}/leaked-tokens/{type}/revoke (or /lookup when auto-revoke is off)
                     4 notify on other threads, never delaying or changing the answer: alert recipients, the owner when allowed
                     5 answer GitHub (empty body)
```

Nothing reads the body before the signature checks out. The gateway forwards only the exact public `POST /secret-scanning` to the
service's `POST /`, with the body and both signature headers unchanged, and caps requests at 10 MiB; the service sets no cap of its
own. Register the URL with GitHub without a trailing slash: `https://<host>/picsure/secret-scanning`.

`GET /health` answers `{"status":"healthy"}` for container health checks; the gateway doesn't expose it.

## Settings

Environment variables, with the Spring property each one sets. `.env.example` lists the variables a deployment usually sets.

| Variable | Property | Default | Meaning |
|---|---|---|---|
| `PORT` | `server.port` | `8080` | HTTP listen port. |
| `PSAMA_APPLICATION_TOKEN` | `secret-scanning.psama.application-token` | none, required | Token of the PSAMA application the service calls PSAMA as. Startup fails when it's blank. |
| `PSAMA_URL` | `secret-scanning.psama.base-url` | `http://psama:8090/auth` | PSAMA's base URL, including its `/auth` context. |
| `AUTO_REVOKE_DEFAULT` | `secret-scanning.auto-revoke.default` | `true` | Whether a leaked token is revoked when its type doesn't say. |
| `OWNER_EMAIL_CONNECTIONS` | `secret-scanning.owner-email.connections` | blank | Comma-separated PSAMA connection ids whose users are emailed about their own leaked JWTs. API keys ignore it. |
| `ALERT_RECIPIENTS` | `secret-scanning.alert-recipients` | blank | Comma-separated addresses every alert goes to, such as a security group mailbox. Required once SMTP is on. |
| `SMTP_HOST` | `secret-scanning.notifiers.smtp.host` | blank | SMTP server. SMTP is on only when this and `SMTP_FROM` are both set. |
| `SMTP_PORT` | `secret-scanning.notifiers.smtp.port` | `587` | A STARTTLS submission port. Implicit TLS (465) isn't supported. |
| `SMTP_USERNAME` | `secret-scanning.notifiers.smtp.username` | blank | Blank for no authentication. |
| `SMTP_PASSWORD` | `secret-scanning.notifiers.smtp.password` | blank | |
| `SMTP_FROM` | `secret-scanning.notifiers.smtp.from` | blank | Sender, a bare address. A malformed one fails startup. |
| `REQUIRE_NOTIFIER` | `secret-scanning.require-notifier` | `false` | Fail startup when no notifier other than the log notifier is on. Set `true` in production. |
| `DEPLOYMENT_NAME` | `secret-scanning.deployment-name` | blank, reads "PIC-SURE" | Deployment name in alerts and owner emails. |
| `RUNBOOK_URL` | `secret-scanning.runbook-url` | blank, reads "not configured" | Runbook link in every alert. |
| `SUPPORT_CONTACT` | `secret-scanning.support-contact` | blank, reads "the team that runs \<deployment name\>" | Who an owner email tells the owner to contact. |
| `GITHUB_TOKEN` | `secret-scanning.github.token` | blank | A GitHub token with no scopes; raises the key endpoint's limit of 60 requests an hour. |
| `JAVA_OPTS` | | blank | Extra JVM options, such as `-Xmx256m` or `-D` properties. |

Settings with no variable of their own, overridable as `-D<property>=…` in `JAVA_OPTS`:

| Property | Default | Meaning |
|---|---|---|
| `secret-scanning.github.keys-url` | `https://api.github.com/meta/public_keys/secret_scanning` | Where GitHub's signing keys are fetched. Only change it on a non-production instance (see [Sending a test delivery](#sending-a-test-delivery)). |
| `secret-scanning.github.key-cache-ttl` | `1h` | How long fetched keys are used before a refresh. A key identifier the service doesn't hold triggers a refetch, at most once a minute (every 10 seconds after a failure). |
| `secret-scanning.response-deadline` | `10s` | How long processing may run, counted from the delivery's arrival, before GitHub gets a 200 anyway. GitHub wants an answer within 15 seconds. |
| `secret-scanning.types.<name>.*` | five types, below | The token-type table. |
| `spring.lifecycle.timeout-per-shutdown-phase` | `20s` | See [Stopping the service](#stopping-the-service). |

Fixed in `application.yml`: outbound calls (GitHub's keys and PSAMA) connect within 2 seconds, read within 5, and don't follow
redirects; multipart parsing is off, so every body reaches the signature check exactly as sent.

### Token types

| Name | Prefix | PSAMA type | Format | Auto-revoke | Owner may be told |
|---|---|---|---|---|---|
| `api-key-user` | `picsure_u_` | `api-key` | API key checksum | default | yes, when the key has an email |
| `api-key-platform` | `picsure_p_` | `api-key` | API key checksum | default | yes |
| `long-term` | `picsure_l_` | `long-term-token` | JWT | default | yes, when the connection is listed |
| `auth` | `picsure_a_` | `auth-token` | JWT | default | yes, when the connection is listed |
| `introspection` | `picsure_i_` | `introspection-token` | JWT | `false` | no |

A type's own `auto-revoke` (for example `secret-scanning.types.introspection.auto-revoke=true`) overrides `AUTO_REVOKE_DEFAULT`.
Revoking an introspection token rotates it, which breaks the gateway until it's redeployed with the new one.

PSAMA registers only `api-key` today. A leaked token of the three JWT types therefore ends `FAILED`: GitHub gets a 503 (unless the
response deadline passed first) and may retry, and every attempt alerts the recipients. GitHub's retries are undocumented and can't
be relied on to outlast PSAMA's missing support for the type, so revoke such a token by hand. GitHub won't send tokens of these
types until their patterns are registered.

### Deploying

- **PSAMA.** Register an application in PSAMA under the name in PSAMA's `secret.scanning.application.name`
  (`SECRET_SCANNING_APPLICATION_NAME`, default `SECRET_SCANNING`) and give the service that application's token as
  `PSAMA_APPLICATION_TOKEN`. PSAMA accepts no other application's token on its leaked-token endpoints.
- **PSAMA's address.** The shipped `http://psama:8090/auth` is for PSAMA on the same private container network. Any other path
  needs an `https://` base URL, because the service sends its application token and the leaked token on that hop.
- **Email.** Set `SMTP_HOST`, `SMTP_FROM` and `ALERT_RECIPIENTS`, and `REQUIRE_NOTIFIER=true` so that a missing setting fails
  startup instead of leaving alerts in the log. An empty `SMTP_HOST` or `SMTP_FROM` turns SMTP off with one WARN line naming them
  (an `SMTP_FROM` of only spaces fails startup instead).
  A wrong but well-formed host, port, username or password only shows at the first send, so [send a test
  delivery](#sending-a-test-delivery) after enabling SMTP.
- **Order.** Start the service before, or with, a gateway that has the `secret-scanning` route. Until it runs, the gateway answers
  500 on `POST /secret-scanning`. `SECRET_SCANNING_URL` on the gateway overrides where it forwards
  (default `http://pic-sure-secret-scanning:8080`).

### Stopping the service

On `SIGTERM` the web server stops taking requests and waits up to `spring.lifecycle.timeout-per-shutdown-phase` (20 s) for requests
in progress. Then deliveries still being processed get another 20 s, and notifications still being sent another 20 s after that.
Whatever is still running then is logged with a WARN and lost. A stop can take about **60 seconds**, so the container's stop timeout
must be longer than that (podman's default is 10 seconds; use `podman run --stop-timeout 75` or `podman stop -t 75`, and a matching
`TimeoutStopSec` in a systemd unit).

## What GitHub gets back

| Status | When |
|---|---|
| 401 | The signature headers are missing or blank, the key identifier isn't in GitHub's list, or the signature doesn't verify against the body. |
| 503 | GitHub's signing keys can't be fetched and the service holds no list, or holds one without that identifier while its last fetch failed (GitHub may have rotated). |
| 400 | The signature verified, but the body isn't a JSON array of objects. |
| 503 | Processing threw an unexpected error. The delivery is still logged, without the exception's message. |
| 503 | Processing finished within the deadline and at least one match ended `FAILED`. GitHub retries, and every action is safe to repeat. |
| 200 | Processing finished with no `FAILED` match, or the deadline passed first. Processing then carries on, and later failures are only logged and alerted. |

The body is always empty: no false-positive feedback is sent to GitHub. An element without a token is skipped and counted, and a
token repeated in one delivery is processed once.

Each match ends in one outcome:

| Outcome | When | Alert recipients | Owner |
|---|---|---|---|
| `REVOKED` | PSAMA revoked an active token | "Leaked token revoked" | when allowed |
| `NOT_REVOKED` | Auto-revoke is off and PSAMA found an active token | "NOT revoked, revoke it manually" | no |
| `INACTIVE` | Already revoked or expired, including GitHub's repeats | nobody | no |
| `UNKNOWN` | One of our types, but PSAMA doesn't know the token | "Unknown leaked token" | no |
| `FAILED` | PSAMA unreachable, answering an error (401, 403, 404, 5xx) or an unreadable body | "Could not process" | no |
| `NOT_OURS` | No prefix of ours, or our prefix with the wrong shape (an API key failing its length or checksum, a malformed JWT); PSAMA isn't asked | nobody | no |

Alerts are never de-duplicated: each `NOT_REVOKED`, `UNKNOWN` or `FAILED` token is one email on every delivery, GitHub's retries
included. The owner is told only about a revoked token, when the type allows it and PSAMA gave an email address; for a JWT type the
owner's connection must also be in `OWNER_EMAIL_CONNECTIONS`. Every alert says whether the owner is being told, and why not; "yes"
is the decision, not a delivery receipt. Each notifier gets three attempts per message, 2 seconds apart, and a message that fails
all three is logged at ERROR with the token's SHA-256.

## Logging

Logs are JSON lines on stdout. They may carry:

- the per-request id, the status, and the counts of matches and skipped elements;
- for each token, the action, our type name, its SHA-256 and its display form (our prefix plus 8 characters; for a token that isn't
  ours, at most its first 12 characters and never more than half of it);
- the type of an exception, without its message, except the service's own PSAMA failures, whose message names the cause (for
  example PSAMA unreachable, the application token rejected, or a token type PSAMA doesn't register).

They never carry the full token, the `url`, `source` or `type` GitHub sent, the owner's name or address, an email's subject or body,
PSAMA's answers or the application token. Under GitHub's partner agreement (§7.1) GitHub's URL, source and type must be deleted
within 30 days, and logs go to Splunk and are kept for longer. GitHub's type is discarded; the URL and source appear only in emails,
both the alerts and the owner's message. The token is a credential; the SHA-256 is the form GitHub accepts for false-positive
reports.

## Sending a test delivery

Only on a non-production instance: pointing `keys-url` at your own key server lets anyone holding your test key sign deliveries.

These commands make a test key pair, serve its public key in the format of GitHub's key endpoint, sign a delivery and post it.
Run them in an empty scratch directory; nothing in it is needed later. Set `REPO` to your pic-sure checkout, `PORT` to the
service's port and `KEYS_PORT` to a free port for the key server.

```bash
REPO=~/pic-sure
PORT=8080
KEYS_PORT=8000

# A P-256 key pair, as GitHub uses. Generated here; never commit it.
openssl ecparam -name prime256v1 -genkey -noout -out test-key.pem
openssl ec -in test-key.pem -pubout -out test-key.pub.pem

# The key list, in the format of GitHub's key endpoint, served on KEYS_PORT from a directory that holds nothing else.
mkdir keys
python3 -c 'import json; print(json.dumps({"public_keys": [{"key_identifier": "local-test-key", "key": open("test-key.pub.pem").read(), "is_current": True}]}))' > keys/keys.json
python3 -m http.server "$KEYS_PORT" --bind 127.0.0.1 --directory keys &
KEYS_PID=$!
```

Start the service against that key server, with Java 25 and the module built (`mvn -pl services/pic-sure-secret-scanning -am
package -DskipTests` in `$REPO`):

```bash
PORT=$PORT PSAMA_APPLICATION_TOKEN=test-application-token GITHUB_TOKEN= \
  java -Dsecret-scanning.github.keys-url=http://127.0.0.1:$KEYS_PORT/keys.json \
  -jar "$REPO"/services/pic-sure-secret-scanning/target/pic-sure-secret-scanning-*.jar &
SERVICE_PID=$!
```

`GITHUB_TOKEN` is cleared because the service sends it to whatever `keys-url` names. On a test stack, set
`JAVA_OPTS=-Dsecret-scanning.github.keys-url=<URL of keys.json>` and a blank `GITHUB_TOKEN` in the service's environment instead,
serve only the `keys` directory somewhere the container can reach, and post to the stack's public
`https://<host>/picsure/secret-scanning` (the container publishes no port). When you're done there, remove the `keys-url`
override, restore `GITHUB_TOKEN` and restart the service: until then it trusts only your test key and rejects GitHub's deliveries.

Sign a delivery and post it. The token is a made-up word, so the service needs no PSAMA and sends no email for it:

```bash
printf '%s' '[{"token":"placeholder-not-a-token","type":"example_type","url":"https://github.com/example/repo/blob/main/README.md","source":"content"}]' > delivery.json
openssl dgst -sha256 -sign test-key.pem -out delivery.sig delivery.json
curl -i "http://127.0.0.1:$PORT/" \
  -H 'Content-Type: application/json' \
  -H 'Github-Public-Key-Identifier: local-test-key' \
  -H "Github-Public-Key-Signature: $(openssl base64 -A -in delivery.sig)" \
  --data-binary @delivery.json
```

Expect `HTTP/1.1 200` with an empty body, and a log line `Secret scanning request <id> answered 200, handled: 1 matches, 0
skipped`. Change one byte of `delivery.json` after signing and the answer is 401.

To test revoking and email on a test stack, replace the token with a throwaway API key minted on that stack, with an email address:
with auto-revoke on and SMTP configured, it is revoked, and the alert recipients and the key's owner are emailed (with auto-revoke
off, it stays active and only the alert recipients are told). A made-up value with our prefix doesn't work, because it
fails the API key checksum and ends `NOT_OURS`. Stop the key server and the service (`kill $KEYS_PID $SERVICE_PID`) when you're
done.

## Runbook

1. Read the alert: type, display prefix, deployment, action taken. The display prefix is PSAMA's own when the alert says so.
   When it says "the service's display form; PSAMA gave none" (always for "Unknown" and "Could not process"), PSAMA's display
   prefix for an API key is the 8 characters after `picsure_u_` or `picsure_p_` in it, so that is what to search for in PSAMA.
2. "Revoked": contact the owner if the alert says the owner wasn't told. "Yes" means a message is being sent; if one failed, an
   ERROR line with the token's SHA-256 says so.
3. "NOT revoked" (auto-revoke is off for the type): revoke it by hand.
   - API key: Admin → API keys → revoke by display prefix, or `PUT /auth/apiKey/{uuid}/revoke`.
   - Long-term token: ask the user to refresh it, or clear it from the admin side.
   - Introspection token: rotate it with `Rotate PIC-SURE Stack Secrets`.
4. "Unknown": the token may belong to AIM-AHEAD, a dev or stage stack, or another institution's install. Check ours by display
   prefix (step 1). Don't pass GitHub's match data (the token, URL, source or type) to another organisation.
5. "Could not process": check that PSAMA is up, that `PSAMA_APPLICATION_TOKEN` is the registered application's current token, and
   whether PSAMA supports the token's type; the service's WARN line for the token names the cause. GitHub retries a 503 (how often
   and for how long isn't documented), and each retry alerts again. A failure after the response deadline was answered 200 and is
   not retried. Either way, once PSAMA works, check the token and revoke it by hand if it's still active.
6. False positive: report it to GitHub with the token's SHA-256.
7. Exposure of GitHub's match data (such as an alert or owner mailbox reached by someone who shouldn't have it): the partner
   agreement (§6.4) requires telling GitHub within 72 hours.

## Building and testing

```bash
mvn -pl services/pic-sure-secret-scanning -am verify
```

`SecretScanningChainTest` runs the whole service on a random port against a WireMock GitHub key server and PSAMA, with requests
signed by a key generated at test time.
