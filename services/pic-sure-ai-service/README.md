# pic-sure-ai-service

`pic-sure-ai-service` is the AI-assisted-search chat endpoint: it runs the Bedrock Converse tool-use
loop for `POST /ai/chat` (reachable externally as `POST /picsure/ai/chat` once the outer `/picsure`
prefix in front of the gateway applies) and acts as an MCP client against the gateway's MCP endpoint,
replaying the caller's bearer JWT untouched on every call. It never mints, caches, or exchanges a
credential of its own.

## More documentation

| Doc | Read it when |
| --- | --- |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | You need the diagrams (system context, one chat turn, the guard loop, authorization, ownership and idempotency) or the error contract. |
| [docs/GUARDS.md](docs/GUARDS.md) | You are changing how the service checks or repairs what the model does, or chasing a model-behavior bug. Holds the full guard table and the known limits. |
| [docs/MODEL.md](docs/MODEL.md) | You are choosing or swapping the reasoning model, or the `aws-sdk` / `http` provider. |
| [docs/DEBUGGING.md](docs/DEBUGGING.md) | You are reading logs for a turn, or turning on DEBUG output. |
| [docs/AWS_CREDENTIALS.md](docs/AWS_CREDENTIALS.md) | You are setting up Bedrock credentials on EC2 or locally. |

## API

Both routes exist only when `AI_ENABLED=true`; otherwise they answer 404. Every request needs `Authorization: Bearer <jwt>` and the assisted-search privilege (see [Who may use the assistant](#who-may-use-the-assistant)).

| Route | Purpose |
| --- | --- |
| `POST /ai/chat` | One chat turn. Body: `message` (required, max 4000 chars), `conversationId` (required), `requestId` (required, one per message), and the researcher's current `query`, `facets`, `search` (each optional), and `openAccess` (optional; `true` when the UI is on an open-access page, so a logged-in researcher gets the open tools and prompt only; blank or false leaves the caller's own access type in charge, and it can never widen it). Returns `response` plus `query`, `facets` and `search` **only when the turn changed them**; a part that is present replaces that part of the screen whole. `query` carries only `select`, `phenotypicClause` and `genomicFilters`. |
| `GET /ai/chat/{requestId}` | The stored reply to an earlier message: 200 with the reply, 202 while it is still being answered, 404 when nothing is stored (never arrived, failed, or expired). This is the retry path after a dropped connection. |

There is deliberately no `consents` field: access control is solely a function of the caller's JWT.

A `requestId` runs at most once per caller. Sending it again returns the stored reply without calling the model; reusing it for a
different message or screen state is a 422, and the same message under a new `requestId` while the first is still running is a 409.
Error statuses and `errorType`s are listed in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#6-error-contract).

## Who may use the assistant

Three layers decide whether a user gets the assistant. All must allow it.

| Layer | Where | Effect |
| --- | --- | --- |
| Deployment | `AI_ENABLED` (this service) | `false`: no chat endpoint exists, so both routes answer **404** for everyone. |
| Feature flags | `ENABLE_ASSISTED_SEARCH` (Explorer), `ENABLE_ASSISTED_SEARCH_DISCOVER` (Discover) in the UI | Whether the UI offers the assistant on that page. Independent of `AI_ENABLED` and of the privilege: some environments grant the privilege but do not want the feature. The service never sees these flags. |
| User privilege | This service | The caller must hold the assisted-search privilege, or both routes answer **403**. |

The privilege is `ASSISTED_SEARCH`, the same name in every deployment and for both pages. The service does not tell Explorer from Discover. Which page shows the assistant is the UI's
flags. The privilege is granted through roles like any other, and is created in PSAMA by a migration per deployment line (nothing in this
repo seeds it): add it to a role and give the role to the users.

Enforcement is a `@PreAuthorize` guard on both handlers (`ChatController`) against the `X-User-Privileges` header the gateway sets after
PSAMA introspection, read by `GatewayPrivilegesFilter`. The service does no access-rule evaluation of its own. `GET /ai/chat/{requestId}`
requires the same privilege as the `POST`. The guard runs after the `Authorization` (401) and body (400) checks and before anything else,
so a rejected caller never reaches the model, the MCP gateway or the turn store.

**The assistant's own MCP calls rely on `ASSISTED_SEARCH`, not on `PIC_SURE_MCP`.** To answer a turn the service calls the dictionary and count tools on `pic-sure-mcp` through the gateway's `/mcp` route, replaying the user's token. `/mcp` otherwise requires `PIC_SURE_MCP`, which assistant users do not get from `ASSISTED_SEARCH` (so they cannot connect their own model to the same counts). Every MCP call therefore also carries `X-PIC-SURE-AI-TOKEN` (`AI_SERVICE_TOKEN`, shared with the gateway). The gateway verifies it, checks the user's token with PSAMA, telling it the caller is `ai-service`, so the user must pass the assistant's rule (`AR_AI_SERVICE_CALLER`, which `ASSISTED_SEARCH` carries) instead of the `/mcp` one, and `pic-sure-mcp` admits the call as `ai-service`. A user with `ASSISTED_SEARCH` is the only one who gets that far, because this service's own guard runs first. A blank or mismatched token makes every tool call fail: the gateway answers 401 for a wrong value and `pic-sure-mcp` answers 403 for none.

**Open-access (unauthenticated) callers are rejected with 403.** They carry no privileges, and the UI shows the assistant only to
signed-in users holding the privilege, so there is no open-access assistant. A request that reaches the service with no identity headers
is rejected the same way.

## Conversation history

Conversations are kept in this instance's memory (Caffeine), keyed by the caller's identity and `conversationId`. The model reads each
earlier message and final reply, not the earlier tool exchanges; the stored tool results only rebuild what the guards have seen
(concept paths, facets, unmatched terms), so an earlier lookup does not force a re-search. The screen state sent on the latest
message always wins over anything an earlier turn described, and what the researcher removed by hand since the last proposal is
passed to the model so it does not add it back.

- **State is lost on restart and is not shared between instances.** Run one instance, or sticky sessions, until a shared store
  exists (a new implementation of `ConversationStore` / `TurnResultStore`, selected by `AI_CONVERSATION_STORE`).
- A failed turn, or one that ends in the fallback text, is not stored, so a retry starts from the same place.
- A turn cut off after it found something is stored, and its reply asks the researcher to say "continue". The next turn is shown its lookups
  (at most 100,000 characters, the latest first), so it does not search again. Once a turn finishes, they are no longer shown.
- The owner key is the gateway user id for logged-in callers, and a hash of the token for anything else.

> [!WARNING]
> Deploy this service only behind the gateway; never expose it directly to clients. Conversation history and stored turn results are
> keyed by the caller's identity, which the service reads from the `X-User-Id` and `X-Picsure-Access-Type` headers the gateway sets
> after token introspection. The service does not authenticate the gateway itself, so anyone who can reach it directly could supply
> another user's identity headers and read that user's stored replies.

## Tools the model is offered

The gateway's MCP tools (from `pic-sure-mcp`) plus one local tool, minus exclusions:

- `search_concepts`, `list_facets`, `get_concept`, `get_concepts`: always.
- `authorized_count_participants`, `authorized_cross_count`, `authorized_study_counts`: exact counts filtered by the caller's own
  consents, run with their token. `authorized_study_counts` is participants per study: by study consent concept when the open channel
  lists them per study, otherwise (the usual case) by dataset from the dictionary (see `pic-sure-mcp`). **Offered to logged-in (`authorized`) callers only.**
- `search_genes`: which genes the data holds variants for, names only. Offered to logged-in callers only.
- `count_participants`, `cross_count`: obfuscated open-access counts that ignore consents. Offered only to open-access turns: a
  request with `openAccess: true` (the Discover page), or an open-access caller. A turn never gets both kinds of count, so an
  obfuscated number is not mistaken for the researcher's own. Open-access callers are rejected with 403 before the tool set is chosen
  (see [Who may use the assistant](#who-may-use-the-assistant)), so through the gateway only the `openAccess` flag reaches these.
- `get_adapter_code`: withheld by default (`AI_MCP_EXCLUDED_TOOLS`).
- `propose_query` (local, never sent to the gateway): proposes a query, facet selection and/or search for the researcher to review.
  The selected variables are a change (`addSelect` / `removeSelect`), not a list.

When changing what `pic-sure-mcp` exposes, check both sides' current code (argument names especially) rather than trusting older
test-run logs: the two services are developed in the same tree and have drifted before.

## Analysis workbench (`run_code`)

`POST /ai/workbench/chat` (and `GET /ai/workbench/chat/{requestId}`) is the chat with two more local tools, `run_code` and
`describe_data`, which run model-written Python on the data the researcher has loaded. It exists only with `AI_ENABLED` and
`AI_WORKBENCH_ENABLED` both `true`, and needs the `ASSISTED_SEARCH` privilege. Plain `/ai/chat` never offers the tools.
A request that asks for open access is refused with 403. So is, with 400, a `conversationId` that is not 1 to 128 letters, digits, `.`,
`:`, `_` or `-`, because it names a kernel in the sandbox.

While a turn is still running, `GET /ai/workbench/chat/{requestId}` answers 202 with what it has done so far, so the browser can poll it:
`{"cells": [{cellId?, language, code, status, outcome?, viewRef?}], "updates": [{text}]}`, both in order. `status` is `running` or
`done`; `cellId`, `outcome` and `viewRef` come only once a cell is `done`, because the sandbox names a cell when it ends. A cell the
sandbox could not run is taken out again. An entry never holds output, error text or view content. A turn with no cells and no updates
answers a 202 with no body, as plain chat always does.

The updates are what the assistant sent with a third local tool, `update_user`, while still working: at most 5 a message, each up to 4,000
characters. The finished reply repeats them as `updates`. Each of the first two gives the turn a fresh `AI_MAX_TOOL_ITERATIONS` rounds, so a
workbench turn makes at most three times that many model calls, plus one. A message sent with a paper starts with
`AI_WORKBENCH_PAPER_MAX_TOOL_ITERATIONS` rounds instead, and an update never leaves it fewer than it had. The limits on code runs and loads never start again.

A reply that ran out of steps, or was refused a run at `AI_WORKBENCH_MAX_RUNS_PER_TURN`, and kept what it had carries `unfinished: true`, on
either chat endpoint, and sending "continue" carries on from it. It is absent from every other reply, including the "please try rephrasing" one, which keeps nothing.

`POST /ai/workbench/paper?conversationId=...` attaches a research paper to a conversation. The body is the PDF itself
(`Content-Type: application/pdf`), and the answer is `{"paperId", "pages", "figuresReadable"}`. The PDF is read in the caller's sandbox, never in this service.
A refusal carries a message for the researcher and one of these `errorType`s: `paper_too_large` (413), `paper_not_pdf` (415, or 422 when the
content is not a PDF), `paper_damaged`, `paper_locked`, `paper_no_text`, `paper_too_many_pages`, `paper_too_much_text`, `paper_timeout` or
`paper_already_attached` (422), or `paper_unavailable` (503, worth another try). A conversation takes one paper. A chat message names it in
`paperId`, and its text then goes to the model as `untrusted_paper`, ahead of the oldest kept message sent with it, so the model provider
sees the paper's text. The text is held in memory only, for as long as the conversation, and is never logged. A message naming a paper the
service no longer holds, such as after a restart, gets a 410 `paper_gone`. Before the turn's first load with a paper, the model must send an
update saying what it is about to load.

**Looking at pictures.** With `AI_WORKBENCH_GATE_INCLUDE_IMAGES` on, the model has two more tools. `view_chart` asks what the charts of a cell
show, and `view_paper_page`, on a message sent with a paper, asks what one of its pages shows. Each is a model call of its own, to the same
model: the picture goes there with the question, and only the answer, as text, joins the conversation. A chart is derived from patient data, so
its picture goes to the model provider, and its description is not kept for later messages. The description of a page is kept. To draw pages the
service also holds the PDF itself, in memory, for as long as the conversation. All the PDFs together may take 200 MB; past that the oldest goes,
and that paper's pages can no longer be shown. `figuresReadable` in the upload's answer says whether pages can be looked at. This needs a
sandbox image that has `render_page.py`; with an older one, looking at a page fails and the turn goes on.

`GET /ai/workbench/view/{viewRef}` returns what one cell produced, for the reference a reply's `cells[].viewRef` / `views[]` carries:
`{"items": [...]}` in the order produced. Each item is one of `text` (`stream?`, `text`), `table` (`columns[{name,dtype}]`, `rows`,
`totalRows`, `truncated`), `figure` (`png` base64, `alt?`), `error` (`ename`, `evalue`, `traceback[]`) or `withheld` (`type`,
`reason`, never content). A `text` or `error` cut at the text limit has `truncated: true` and ends in `... truncated`. Only those kinds leave the sandbox; HTML, SVG, scripts and widgets are `withheld`. A reference that is unknown,
another caller's, evicted, or whose session ended answers 404. Views are held in memory only and sent `Cache-Control: no-store`.

### Who can use it

Two things gate the workbench: `AI_WORKBENCH_ENABLED`, a per-deployment switch (off answers 404 and offers no tools), and the
`ASSISTED_SEARCH` privilege, the same one plain chat needs. So with the switch on, every user who can use the assistant can run code.
There is deliberately no separate workbench privilege, to keep the gate simple while the service is not yet deployed.

If per-user control is needed later (a pilot group in a shared environment, or revoking code execution without removing chat), add a
dedicated privilege and require it **and** `ASSISTED_SEARCH`:

- Add `WORKBENCH` to `AuthNaming.AuthRoleNaming` in `pic-sure-auth-microapp`. The `api-conventions` rules read that class as the list of
  authorities a guard may name, so any other name fails `preauthorize-uses-standard-form`.
- Seed the privilege and grant it to the intended roles in the deployment migrations.
- Guard both handlers on `WorkbenchChatController`. The convention allows only `hasAuthority('A')` or `hasAnyAuthority('A', 'B')`, and
  `hasAnyAuthority` means *either*, so an AND needs one of: extend `SecurityRules` to accept ANDed `hasAuthority` calls; or guard on
  `WORKBENCH` alone and let the downstream `ASSISTED_SEARCH` check on the `pic-sure-mcp` lookups cover the other (a caller without it
  then gets tool errors rather than a 403); or check `ASSISTED_SEARCH` in code, which keeps it out of the OpenAPI document.
- Restore the controller tests that a caller holding only one of the two privileges gets 403.

Where the code runs is the `AnalysisWorkbench` interface: one session per caller, holding the loaded data, and one Python kernel per
conversation inside it, so a caller's conversations share the data but not each other's variables. `SandboxRunner` is the real
implementation; with the workbench on and no other `AnalysisWorkbench` bean it is the one used, and it needs `AI_WORKBENCH_SANDBOX_IMAGE`
(startup fails without it).

### The runner

`SandboxRunner` starts one container per caller from the pinned sandbox image, through the container runtime's CLI (`docker` or `podman`, same arguments), with the caller's cohort file on a per-session runtime volume mounted at `/scratch`. It talks to the bridge in the container over stdin and stdout, one JSON message per line, and treats everything the bridge sends as hostile: a line that is malformed, over `AI_WORKBENCH_MAX_LINE_BYTES` or of an unknown type, a sandbox that is not the pinned image, or one that does not say `ready` within `AI_WORKBENCH_READY_TIMEOUT` ends the session. A cell that outruns its timeout is interrupted; after `AI_WORKBENCH_KILL_GRACE` its kernel is shut down; after that again the whole container is killed. Whenever a session ends, in any way, its container, volume and views are removed; a start-up sweep removes what a crash left. The containers run with `--log-driver none`, because their stdout carries what the cells print and the runtime would otherwise keep it in its log. `run` refuses until `loadData` has put a file in the session. The container runtime's API socket must be reachable by the service (a mounted Docker socket is root on the host: prefer rootless Podman). The classes are in `ai.workbench`; the settings are in the table below.

- **What is kept.** The conversation keeps each `run_code` cell's code and how it ended (`succeeded`, `errored` or `timed_out`, reported
  by the workbench in `CellResult.outcome`), never its output. A call that never ran (bad arguments, over the run cap) or that failed
  because the workbench itself failed keeps nothing, since it says nothing about the cell. The model gets a limited, gated view of each
  run, wrapped as untrusted sandbox output; the browser gets view references, never content.
- **Session lifecycle.** The service closes a caller's session when their conversations are dropped, handing the close to a background
  thread so a slow sandbox cannot hold up chats. That is a fast path only: conversations live in memory, so after a restart, or for a
  caller whose turn never stored a conversation, nobody calls it. **An `AnalysisWorkbench` implementation must expire sessions, and the
  kernels of conversations no longer used, once idle longer than `AI_CONVERSATION_IDLE_TIMEOUT`**. It must also keep at most
  `AI_CONVERSATION_MAX_CONVERSATIONS_PER_OWNER` kernels per caller (sent with every `run`), evicting the least recently used. An evicted
  conversation gets a fresh kernel the next time it runs code, which is why the prompt asks for self-contained cells (see the interface
  javadoc).
- **A failed turn restarts the Python kernel.** A turn that ran code and then failed, or ended in the fallback text, is retried from
  scratch, and the model may write the same cells again. So the conversation's kernel is restarted
  (`AnalysisWorkbench.resetKernel(owner, conversationId)`), which drops every variable the failed turn's cells made. The session, the
  loaded data, the caller's other conversations' kernels and the conversation are kept, because setting those up again is the expensive
  part. The prompt asks the model for self-contained cells (no reliance on variables an earlier cell made, no in-place changes to the
  loaded data) because of this. Letting cells build on each other across messages is a possible later change, and would need this restart
  rethought.
- **Reply storage.** Replies from both endpoints are kept in the same store, apart per endpoint, and count toward the same
  `AI_CONVERSATION_MAX_RESULTS_PER_OWNER` cap. Only a caller storing that many replies within the result TTL could push out a reply they
  have not fetched yet; raise the cap if that ever happens.

## Configuration

| Variable | Required | Purpose |
| --- | --- | --- |
| `AI_ENABLED` | no, default `false` | `true` registers the chat endpoint. Left `false`, no chat endpoint exists, so `/ai/chat` and `/ai/chat/{requestId}` answer 404 while the service stays up. With it `false`, `PICSURE_GATEWAY_URL` and `AI_SERVICE_TOKEN` are not required (see below). Set it to `true` wherever the assistant should be offered; other spellings such as `yes` or `1` leave it off. `pic-sure-mcp` must be on too (`MCP_ENABLED=true` on that service, off by default): while it is off, `/mcp` answers 404 and every chat turn fails with 503 `tools_unavailable`. The UI is switched separately (`ENABLE_ASSISTED_SEARCH` for Explorer, `ENABLE_ASSISTED_SEARCH_DISCOVER` for Discover), and users also need the assisted-search privilege: see [Who may use the assistant](#who-may-use-the-assistant). |
| `AI_MODEL_PROVIDER` | no, default `aws-sdk` | `aws-sdk` or `http` — which `ConverseModelClient` is active. |
| `BEDROCK_REGION` | no, default `us-east-1` | AWS region, `aws-sdk` provider only. |
| `BEDROCK_MODEL_ID` | no, default `openai.gpt-oss-120b-1:0` | Bedrock model id, `aws-sdk` provider only. The model must support Converse tool use and be in the deployment's IAM allowlist — see [Choosing a model](docs/MODEL.md#choosing-a-model). |
| `BEDROCK_MAX_TOKENS` | no, default `1024` | Max output tokens per Converse call, `aws-sdk` provider only. 1024 truncated answers mid-sentence in testing; 4096 was used for the runs in [docs/MODEL.md](docs/MODEL.md#choosing-a-model). |
| `BEDROCK_SOCKET_TIMEOUT` | no, default `30s` | How long a Bedrock call may go without a response before the AWS SDK retries it, `aws-sdk` provider only. Lowered from the SDK's 90s because some calls stall and then succeed at once on retry; see [Known limits](docs/GUARDS.md#known-limits-not-handled-by-the-service). |
| `SPRING_AI_BEDROCK_CONVERSE_CHAT_OPTIONS_TEMPERATURE` | no | Optional sampling temperature (Spring AI's own property, not read by this service's code). Not needed for `openai.gpt-oss-120b-1:0`, which called tools correctly without it. |
| `AI_MODEL_HTTP_BASE_URL` | yes, if `AI_MODEL_PROVIDER=http` | Base URL the Converse POST is sent to. |
| `AI_MODEL_HTTP_API_TOKEN` | yes, if `AI_MODEL_PROVIDER=http` | Bearer token sent as `Authorization`. |
| `AI_MODEL_HTTP_MODEL_ID` | yes, if `AI_MODEL_PROVIDER=http` | Model id substituted into `/model/{modelId}/converse`. |
| `AI_MAX_TOOL_ITERATIONS` | no, default `8` | Hard cap on tool-call round-trips per chat turn. Reaching it costs one more model call, asking the model to answer from what it has (see [Guarding against model behavior](docs/GUARDS.md)), so a turn makes at most this many plus one model calls. On the workbench, `update_user` can extend that to three times this many plus one (see [Analysis workbench](#analysis-workbench-run_code)). |
| `AI_MAX_FILTERS` | no, default `100` | Most filters (subqueries count too) a query may hold and still be read or proposed by the model; at least 1. Over it, the researcher's query is withheld from the model and the model's own proposals are refused (see [Guarding against model behavior](docs/GUARDS.md)). The UI has no such limit: it only bounds what is resent to the model on every call, and the model is told the limit is its own. |
| `AI_DEBUG_LOGGING` | no, default `false` | Local use only: `true` logs debug lines, which may hold patient data, and warns at start. Off drops every DEBUG and TRACE line, whatever `LOGGING_LEVEL_*` says; see [Debugging](docs/DEBUGGING.md). |
| `LOGGING_SERVICE_URL` / `LOGGING_API_KEY` | no, but required for auditing | Where the workbench's audit events go. With either unset no event is sent, and one INFO line at start says so; see [Audit events](docs/DEBUGGING.md#audit-events). |
| `AI_WORKBENCH_ENABLED` | no, default `false` | `true` (with `AI_ENABLED`) registers `/ai/workbench/chat` and the code-execution tools; see [Analysis workbench](#analysis-workbench-run_code). |
| `AI_WORKBENCH_MAX_RUNS_PER_TURN` | no, default `5` | Most `run_code` calls in one turn; the next gets a tool error and the model is told to answer. At least 1. |
| `AI_WORKBENCH_CELL_TIMEOUT` | no, default `30s` | The longest one cell may run. Passed to the workbench, which enforces it. Must be positive. |
| `AI_WORKBENCH_SANDBOX_IMAGE` | yes, with the workbench on | The pinned sandbox image by image ID (`sha256:...`); a tarball loaded with `docker load` has no registry digest. Startup fails when it is blank. |
| `AI_WORKBENCH_RUNTIME` | no, default `docker` | `docker` or `podman`. |
| `AI_WORKBENCH_SANDBOX_USER` | no, default `10001:10001` | `uid:gid` of the image's `sandbox` user; the scratch helpers run as it. |
| `AI_WORKBENCH_IDLE_TIMEOUT` | no, default `0s` | How long a session or kernel may go unused. `0s`, or anything below `AI_CONVERSATION_IDLE_TIMEOUT`, means that timeout. |
| `AI_WORKBENCH_READY_TIMEOUT` / `AI_WORKBENCH_RESTART_TIMEOUT` | no, defaults `10s` / `60s` | How long a started sandbox has to say `ready`, and a restarted kernel to say so again. |
| `AI_WORKBENCH_KILL_GRACE` | no, default `5s` | After a cell's timeout: interrupt, then this long before the kernel is shut down, then this long before the container is killed. |
| `AI_WORKBENCH_REAP_INTERVAL` / `AI_WORKBENCH_SWEEP_ON_START` | no, defaults `30s` / `true` | How often idle sessions are looked for; whether leftovers from a crash are swept at start-up. |
| `AI_WORKBENCH_PIDS_LIMIT` / `AI_WORKBENCH_MEMORY` / `AI_WORKBENCH_CPUS` | no, defaults `256` / `1g` / `1.0` | Sandbox limits. Memory is also the swap limit. |
| `AI_WORKBENCH_SECCOMP_PROFILE` | no, default blank | Path of a seccomp profile for the runtime to load; blank uses the runtime's default. |
| `AI_WORKBENCH_MAX_LINE_BYTES` / `AI_WORKBENCH_MAX_OUTPUT_BYTES` | no, defaults `8388608` / `16777216` | The longest line the sandbox may send, and the most output kept for one cell. A longer line ends the session, so the line limit must be at least `AI_WORKBENCH_VIEW_MAX_IMAGE_BYTES` × 4/3 + 64 KiB; startup fails if it is not. |
| `AI_WORKBENCH_REPLAY_MAX_CELLS` | no, default `50` | Most kept cells one `save_notebook` or `rerun_all` replays. A longer analysis is refused before the sandbox is asked, and the model is told to drop or merge cells. A replay counts as one run toward `AI_WORKBENCH_MAX_RUNS_PER_TURN`. At least 1. |
| `AI_WORKBENCH_REPORT_ENABLED` | no, default `false` | Whether a researcher can have a draft report written and download it (`format=report`). It holds tables and charts, so results leave the system: tables over `AI_WORKBENCH_GATE_TABLE_ROW_LIMIT` rows or with the patient ID column are left out, but a small group or a chart with one point per patient is not. |
| `AI_WORKBENCH_LOAD_MAX_LOADS_PER_TURN` | no, default `2` | Most `load_cohort` and `load_variants` calls in one turn, together, failed ones included. At least 1. |
| `AI_WORKBENCH_LOAD_MAX_ROWS` / `AI_WORKBENCH_LOAD_MAX_BYTES` | no, defaults `1000000` / `67108864` | The most data rows and CSV bytes one cohort may hold. A larger result is refused before copying when the query service reports its size, else the load stops when the stream passes the cap. Either way nothing is loaded and the session's earlier data is untouched. Keep `AI_WORKBENCH_LOAD_MAX_BYTES` well below `AI_WORKBENCH_MEMORY`: pandas needs several times a CSV's size to read it, and the 64 MiB default is sized for the 1g default. |
| `AI_WORKBENCH_LOAD_SUBMIT_TIMEOUT` / `_POLL_TIMEOUT` / `_POLL_INTERVAL` / `_FETCH_TIMEOUT` | no, defaults `20s` / `120s` / `2s` / `60s` | The submit call's wait; the whole wait for the query to finish (a status call never outlasts what is left of it, and a 5xx answer is retried until then); the first poll wait, which must be 10ms to 10s (startup fails otherwise) and doubles up to 10s; the result call's wait without receiving data. |
| `AI_WORKBENCH_LOAD_MAX_VARIANTS` / `AI_WORKBENCH_LOAD_VARIANTS_TIMEOUT` | no, defaults `10000` / `180s` | Most variants one `load_variants` may ask for, counted before anything is fetched, and how long it waits for them. HPDS and the query service each hold the whole answer in memory, about 4 bytes per variant per patient (10,000 variants for 5,000 patients is about 200 MB), so lower the limit for a large deployment. The reshaped file also obeys the row and byte limits above. |
| `AI_WORKBENCH_PAPER_MAX_BYTES` | no, default `10485760` | Largest PDF accepted. The gateway refuses a body over 10 MB itself, so raising this alone changes nothing. |
| `AI_WORKBENCH_PAPER_MAX_PAGES` / `AI_WORKBENCH_PAPER_MAX_TEXT_CHARS` | no, defaults `50` / `100000` | Most pages and characters of text in a paper. One over a limit is refused, never cut. The text goes with every model call of the conversation. |
| `AI_WORKBENCH_PAPER_MIN_TEXT_CHARS` | no, default `500` | A paper with less text than this is refused as a likely scan. |
| `AI_WORKBENCH_PAPER_PARSE_TIMEOUT` | no, default `30s` | The longest reading one paper may take. At least `1s`. |
| `AI_WORKBENCH_PAPER_MAX_TOOL_ITERATIONS` | no, default `20` | `AI_MAX_TOOL_ITERATIONS` for a message sent with a paper, which needs many searches before it can load anything. A value below `AI_MAX_TOOL_ITERATIONS` counts as that one. With the defaults such a message makes at most 37 model calls, each carrying the whole paper, and the browser waits about 5 minutes for a reply. |
| `AI_WORKBENCH_VIEWS_PER_OWNER` | no, default `50` | Full views kept in memory per caller; the oldest go first past this or the byte budget below. |
| `AI_WORKBENCH_VIEW_BYTES_PER_OWNER` | no, default `134217728` | Characters of views kept in memory per caller (a rough size); the newest view is always kept. |
| `AI_WORKBENCH_VIEW_MAX_IMAGE_BYTES` | no, default `5242880` | Largest PNG the browser is shown; a larger one is withheld. Raise `AI_WORKBENCH_MAX_LINE_BYTES` with it. |
| `AI_WORKBENCH_VIEW_MAX_IMAGE_PIXELS` | no, default `25000000` | Most pixels (width × height) a PNG may declare; a larger one is withheld. |
| `AI_WORKBENCH_VIEW_MAX_TABLE_ROWS` | no, default `10000` | Most table rows served; the rest are cut and the table says so. |
| `AI_WORKBENCH_VIEW_MAX_TEXT_CHARS` | no, default `1000000` | Most characters of one text item or one traceback served. |
| `AI_WORKBENCH_GATE_*` | no | What the model may see of a run: `TABLE_ROW_LIMIT` 25, `TABLE_EDGE_ROWS` 5, `MAX_COLUMNS` 100, `MAX_CELL_CHARS` 100, `MAX_OUTPUT_CHARS` 8000, `MAX_ERROR_CHARS` 4000, `MAX_RESULTS` 10, `MAX_IMAGE_BYTES` 2000000. |
| `AI_WORKBENCH_GATE_INCLUDE_IMAGES` | no, default `false` | Whether the model may ask what a chart or a page of an attached paper shows ("Looking at pictures" above). Switch it on only with a model that takes images: see [docs/MODEL.md](docs/MODEL.md#images). Off, no picture leaves this service. |
| `AI_MCP_MODE` | no, default `gateway` | `gateway` (a real MCP client against `pic-sure-mcp`). |
| `AI_SERVICE_TOKEN` | yes, if `AI_ENABLED=true` and `AI_MCP_MODE=gateway` | Shared secret sent as `X-PIC-SURE-AI-TOKEN` on every `/mcp` call, so the gateway admits the assistant by `ASSISTED_SEARCH` and not `PIC_SURE_MCP`. Must equal the gateway's `AI_SERVICE_TOKEN`. |
| `PICSURE_GATEWAY_URL` | yes, if `AI_ENABLED=true` and `AI_MCP_MODE=gateway` | Base URL of the gateway's `/mcp` route. Same gateway URL `pic-sure-mcp` itself binds via `picsure.mcp.gateway-url` — one gateway URL, shared across both services' deploy config. |
| `AI_MCP_CONNECT_TIMEOUT` | no, default `5s` | Connect timeout for gateway MCP calls. |
| `AI_MCP_READ_TIMEOUT` | no, default `20s` | Read timeout for gateway MCP calls other than counts. Without one the HTTP client waits forever, so a stuck dictionary call would hang the whole chat turn. |
| `AI_MCP_COUNT_READ_TIMEOUT` | no, default `130s` | Read timeout for the count tools, open and authorized. It is longer than pic-sure-mcp's 120s wait for an authorized cross count, so a slow count usually ends with the MCP's own message; if this timeout fires first, the model is told not to run the same count again. |
| `AI_MCP_EXCLUDED_TOOLS` | no, default `get_adapter_code` | Comma-separated gateway tool names withheld from the model, and refused if it requests one anyway. The default drops the adapter-code tool, which the chat UI has no use for and whose long definition is resent on every model call (tool definitions were most of the ~4,900 input tokens per call). Set it blank to offer every tool. |
| `AI_CONVERSATION_STORE` | no, default `memory` | Where conversations and turn results live. `memory` is the only implementation: lost on restart, not shared between instances. |
| `AI_CONVERSATION_IDLE_TIMEOUT` | no, default `60m` | A conversation idle this long is dropped. Also bounds how stale a replayed lookup can be if the caller's access changes. |
| `AI_CONVERSATION_MAX_TURNS` | no, default `50` | Turns kept per conversation; the oldest go first (and their provenance with them: a path from a dropped turn is refused, never wrongly allowed). |
| `AI_CONVERSATION_MAX_TOTAL_CHARS` | no, default `50000000` | Bound on everything all conversations hold, in characters; least recently used go first. |
| `AI_CONVERSATION_RESULT_TTL` | no, default `60m` | How long a turn's reply stays retrievable by `requestId`. Must be at least the idle timeout; startup fails otherwise, since a late retry would run the turn twice. |
| `AI_CONVERSATION_MAX_RESULTS_PER_OWNER` | no, default `200` | Most turn replies kept for one caller; the oldest go first. A caller past this can run an old `requestId` again, but cannot push out anyone else's replies. Replies from `/ai/chat` and `/ai/workbench/chat` count toward the same cap. |
| `AI_CONVERSATION_MAX_CONVERSATIONS_PER_OWNER` | no, default `2` | Conversations kept for one caller. Starting another drops their least recently used one, and the response to their next message in the dropped one carries a `notice` saying so. |
| `AI_CONVERSATION_MAX_OWNERS` | no, default `10000` | Callers with stored conversations or replies. A new caller past this displaces the caller idle longest, with everything they hold; that caller's next message in a dropped conversation carries a `notice` about system cleanup. Bounds memory against callers that never repeat. |
| `PICSURE_ACTUATOR_EXPOSURE` | no, default `none` (the Docker image sets `health`) | Same actuator-gating convention as every other PIC-SURE service. |
| `PICSURE_ACTUATOR_REQUIRE_TOKEN` | no, default `true` | Whether `/actuator/**` needs the `X-Application-Token` header. |
| `PICSURE_APPLICATION_TOKEN` | no | `X-Application-Token` value for `/actuator/**`. |
| `SERVER_PORT` | no, default `8080` | The context path is always `/ai`. |

The `aws-sdk` provider needs AWS credentials; see [docs/AWS_CREDENTIALS.md](docs/AWS_CREDENTIALS.md). To change provider or model, see [docs/MODEL.md](docs/MODEL.md).

Misconfiguring the `http` provider (any of its three variables blank while selected), or leaving
`PICSURE_GATEWAY_URL` or `AI_SERVICE_TOKEN` blank while `AI_MCP_MODE=gateway` and `AI_ENABLED=true`, fails fast at startup with a clear message,
rather than silently resolving to a blank URL or token.

## Build and test

JDK 25 is enforced. Build from the repository root, not from inside the module: the installed `pic-sure-spring-commons` jar can lag
the source, so `-am` is needed to build the siblings too.

```
mvn -pl services/pic-sure-ai-service -am test -Dsurefire.failIfNoSpecifiedTests=false -Dtest='edu.harvard.hms.dbmi.avillach.ai.**.*Test'
```

The `-Dtest` pattern keeps upstream modules' tests from running. `ArchitectureTest` fails the build if anything outside
`ai.model` touches Bedrock or Spring AI types. Both this module and `pic-sure-mcp` are Spotless-clean and CI runs `spotless:check` on them, so run
`mvn -pl services/pic-sure-ai-service spotless:apply` before you push.

### Helper Scripts

**real-runtime**: `SbxRuntimeChecks` runs the real `ScratchStorage` and the runner against a real Docker or Podman and the real sandbox image. It is a manual tool, not a JUnit test: run it after changing `ScratchStorage`, `RuntimeCommands`, the runner or the sandbox image, and before relying on a new host. How to run it, what it checks and how to read the result: [scripts/real-runtime/README.md](scripts/real-runtime/README.md).

**chat-test**: Model-behavior regressions are checked with the chat-test suite in `scripts/chat-test/` (single- and multi-turn questions run against
a locally built service); see [docs/MODEL.md](docs/MODEL.md#regression-testing-a-model-or-prompt-change). Unit tests cannot show them.
