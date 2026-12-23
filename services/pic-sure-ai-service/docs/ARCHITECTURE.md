# pic-sure-ai-service architecture

How the service is put together today. For configuration see the [README](../README.md). Model choice is in [MODEL.md](MODEL.md), logging in [DEBUGGING.md](DEBUGGING.md), and the full guard table in [GUARDS.md](GUARDS.md).

## 1. Where it sits

The service is one hop behind the gateway. It talks to two things: the reasoning model (Bedrock Converse) and the gateway's `/mcp`
route, which fronts `pic-sure-mcp`. The model and the MCP tools never talk to each other; this service is the only hub.

```mermaid
flowchart LR
    UI["PIC-SURE UI<br/>(Explorer / Discover)"]
    GW["pic-sure-gateway<br/>PSAMA introspection,<br/>stamps X-User-Id,<br/>X-User-Privileges and<br/>X-Picsure-Access-Type"]
    AI["pic-sure-ai-service<br/>/ai/chat"]
    MODEL["Reasoning model<br/>Bedrock Converse<br/>(aws-sdk or http provider)"]
    MCP["pic-sure-mcp<br/>read-only tools"]
    DICT["Dictionary API"]
    HPDS["HPDS<br/>open channel: obfuscated counts<br/>authorized channel: exact counts"]

    UI -- "POST /picsure/ai/chat<br/>Bearer JWT" --> GW
    GW -- "/ai/**" --> AI
    AI -- "Converse request<br/>(IAM or bearer token)" --> MODEL
    AI -- "MCP calls, caller's<br/>Bearer JWT replayed" --> GW
    GW -- "/mcp" --> MCP
    MCP -- "loop-back through gateway" --> DICT
    MCP -- "loop-back through gateway" --> HPDS
```

Two credentials, never mixed:

| Hop | Credential |
| --- | --- |
| UI to gateway to this service, and this service back through the gateway to MCP | The caller's own bearer JWT, passed through untouched. This service never mints, caches or exchanges one. |
| This service to the model | The deployment's AWS identity (default credential chain), or a static bearer token for the `http` provider. Unrelated to PIC-SURE identity. |

The service does no authentication itself. It trusts the identity headers the gateway sets, which is why it must only be
reachable through the gateway.

## 2. One chat turn

`POST /ai/chat` is plain request/response: one request, possibly several model and tool round-trips, one response.

```mermaid
sequenceDiagram
    participant UI
    participant C as ChatController
    participant S as TurnResultStore
    participant L as ToolUseLoopService
    participant M as Model (Converse)
    participant G as Gateway /mcp

    UI->>C: message, conversationId, requestId, query?, facets?, search?
    C->>S: claim(owner, requestId, fingerprint)
    alt already answered
        S-->>C: Existing
        C-->>UI: stored response, no model call
    else running, or same message under another id
        C-->>UI: 409
    else different content under a used id
        C-->>UI: 422
    else Granted
        C->>L: handle(request, caller)
        L->>L: validate screen state, load earlier turns
        L->>G: list tools (caller's JWT)
        loop until the model stops asking for tools, capped
            L->>M: system prompt, history, tool definitions
            M-->>L: text and/or tool calls
            L->>L: guards check each call
            L->>G: allowed data tools (caller's JWT)
            G-->>L: result, or error the model can repair
        end
        L-->>C: reply, plus query/facets/search only if changed
        C->>S: complete (or release on fallback or failure)
        C-->>UI: 200 ChatResponse
    end
```

Things the diagram does not show:

- `propose_query` is handled inside this service and never reaches the gateway. It is the model handing back structured state for
  the researcher to review, not a data-access call.
- Every model call resends the whole in-turn history, so input tokens are summed over the turn (see the `Chat turn:` log line).
- The loop is bounded: `AI_MAX_TOOL_ITERATIONS` round-trips (`AI_WORKBENCH_PAPER_MAX_TOOL_ITERATIONS` for a message with a paper), plus one final call that answers from what it has.

## 3. Inside the loop

The model's tool calls and replies are treated as untrusted. Each tool call passes through the checks below before it runs, and
the reply is checked again before it goes out. The full catalogue, one row per misbehavior, is in
[GUARDS.md](GUARDS.md).

```mermaid
flowchart TD
    A([Model returns]) --> B{Tool calls?}
    B -- yes --> C{Excluded tool?<br/>or count tool for<br/>an authorized caller}
    C -- yes --> X[/"Unknown tool" error/]
    C -- no --> D{Args valid JSON,<br/>every concept path<br/>seen in a result?}
    D -- no --> X2[/Refuse, model can repair/]
    D -- yes --> E{Which tool?}
    E -- propose_query --> P["ProposeQueryTool + ProposalRules<br/>validate, repair, hold the proposal<br/>(local, no gateway call)"]
    E -- search_concepts --> S["Check facets are known,<br/>TermBalancedSearch,<br/>then gateway"]
    E -- other data tool --> G[Gateway call]
    P --> R[Append result to history]
    S --> R
    G --> R
    X --> R
    X2 --> R
    R --> F{Iteration cap, or same error 3 times?}
    F -- yes --> Z["Answer-now result,<br/>one last model call"]
    F -- no --> A
    Z --> T
    B -- no --> H{"Empty reply, unknown paths,<br/>or false 'selection changed' claim?"}
    H -- yes, within retry limits --> W[Ask the model to rewrite] --> A
    H -- no --> T["Reply fixes: proposal written as text,<br/>counted-but-unproposed query,<br/>scrub query JSON, restore paths"]
    T --> U["respond: attach query/facets/search<br/>only where they differ from the screen"]
    U --> V[(Store turn in conversation)]
    V --> O([ChatResponse])
```

### Tool set the model sees

| Tool | Source | Notes |
| --- | --- | --- |
| `search_concepts`, `list_facets`, `get_concept`, `get_concepts` | `pic-sure-mcp` via gateway | Always offered. |
| `count_participants`, `cross_count` | `pic-sure-mcp` via gateway | Obfuscated open-access counts that ignore consents. Offered to every caller. |
| `authorized_count_participants`, `authorized_cross_count` | `pic-sure-mcp` via gateway | Exact counts filtered by the caller's own consents, run with their token. Offered to authorized (logged-in) callers only, whose system prompt says when to use each kind and to keep the two apart. |
| `authorized_study_counts` | `pic-sure-mcp` via gateway | Exact participants per study, as the caller. Authorized callers only. Counts by study consent concept when the open channel lists them per study, otherwise (the usual case) by dataset from cached dictionary candidates (see the `pic-sure-mcp` README). Its studies may be consent paths, so it is treated like a cross count and teaches the path guard nothing. |
| `search_genes` | `pic-sure-mcp` via gateway | Which genes the data holds variants for, as the caller: names only. Authorized callers only. `load_variants` accepts only genes it returned. |
| `get_adapter_code` | `pic-sure-mcp` via gateway | Withheld by default (`AI_MCP_EXCLUDED_TOOLS`) to save input tokens. |
| `propose_query` | This service | Query, facets and search proposals. Selected variables are a change (`addSelect` / `removeSelect`), not a list. |

The system prompt has two variants (open and authorized caller) built from one template, so it stays identical between turns and
cacheable. The researcher's current query, facets and search are appended to the user message as labeled data, not put in the
prompt.

Which variant and tool set a turn gets comes from the gateway's access type, narrowed by the request's optional `openAccess` field.
A logged-in researcher can be on an open-access page, and the service cannot tell which page from the token, so the UI sets
`openAccess: true` there and the turn then runs as an open caller: open prompt, no authorized tools. Blank or false changes nothing.
The field can only narrow, never widen: it is not an authorization signal, and an open caller who sends false still gets no
authorized tool. Conversations and stored replies stay keyed by the caller's real identity, and the flag is part of the request
fingerprint, so a replay with a different flag is a different request.

## 4. Identity, ownership and stored state

### Authorization

The service does not validate tokens: the gateway introspects them with PSAMA and forwards the result as headers. `GatewayPrivilegesFilter`
maps `X-User-Privileges` to Spring authorities, and both `ChatController` handlers carry
`@PreAuthorize("hasAuthority('ASSISTED_SEARCH')")`. That one privilege, with the same name in every deployment, covers Explorer and
Discover alike; the service never sees which page the request came from. The UI flags `ENABLE_ASSISTED_SEARCH` and
`ENABLE_ASSISTED_SEARCH_DISCOVER` decide where the assistant is offered, and are separate from both the privilege and `AI_ENABLED`.

```mermaid
flowchart LR
    R[Request] --> E{AI_ENABLED}
    E -- false --> N["404: no controller bean"]
    E -- true --> A{Authorization<br/>header}
    A -- missing or malformed --> U401[401]
    A -- ok --> V{body valid}
    V -- no --> B400[400]
    V -- yes --> P{"X-User-Privileges<br/>has ASSISTED_SEARCH"}
    P -- no, including open access --> F403[403]
    P -- yes --> H[handler]
```

Open-access callers carry a user id but no privileges, so they get 403, as does a request with no identity headers. The `GET` recovery
route needs the same privilege as the `POST`. The guard runs before the handler body, so a rejected caller never reaches the model, the
MCP gateway or the stores.

### Ownership

Conversation history and finished turn results are keyed by an owner derived from the caller, never by a server session.

```mermaid
flowchart LR
    H["Inbound headers<br/>Authorization, X-User-Id,<br/>X-Picsure-Access-Type"] --> O{access type}
    O -- authorized --> U["owner = user:&lt;id&gt;"]
    O -- other / bypassed gateway --> T["owner = token:&lt;SHA-256 of token&gt;"]
    U --> K["Keys: (owner, conversationId)<br/>and (owner, requestId)"]
    T --> K
    K --> CS[(ConversationStore<br/>turns: message, reply,<br/>tool outputs, sent query)]
    K --> RS[(TurnResultStore<br/>requestId to ChatResponse)]
```

- Both stores are Caffeine-backed, in memory, behind interfaces. State is lost on restart and not shared between instances, so run
  one instance or use sticky sessions. A shared store would be a new implementation selected by `picsure.ai.conversation.store`.
- Open-access callers are rejected with 403 before ownership is used, so ownership has no open-access case. If open access is offered
  later it needs its own owner key: a token hash changes whenever PSAMA reissues the token.
- Only the final reply of each turn is stored for the model to read later. Tool outputs are stored too, but only to rebuild what the
  guards have seen (known concept paths and facets, unmatched terms), so an earlier lookup does not force a re-search. They are not
  replayed to the model.
- The researcher's screen state (`query`, `facets`, `search`) is client-resent on every request and always wins over anything
  described earlier. The service keeps the query it last sent, only to tell the model what the researcher removed by hand since.
- A failed turn, or one that ends in the fallback text, is not stored, so its retry starts from the same place.
- A turn cut off after it found something is stored, and the next turn is shown its lookups, so "continue" picks up from there.

### Idempotency states for `requestId`

```mermaid
stateDiagram-v2
    [*] --> Running: claim granted
    Running --> Done: complete
    Running --> [*]: release (failure or fallback reply)
    Done --> Done: same requestId and same content<br/>returns stored reply
    Running --> Running: same requestId again: POST 409, GET 202
    Done --> [*]: result-ttl expires
```

A reused `requestId` with different content is refused with 422. The same message sent under a new `requestId` while the first is
still running gets 409 with the first id, so the client can `GET /ai/chat/{requestId}` for it.

On the workbench endpoint the 202 also carries the turn's `TurnProgress`: its cells, running or done, and its updates. The store creates
it with the claim, the turn's thread writes it, and it is dropped when the turn ends.

## 5. Package layout

```
edu.harvard.hms.dbmi.avillach.ai
  chat/    ChatController, ToolUseLoopService (the loop), ProposeQueryTool + ProposalRules + ProposeQueryInput,
           ConceptPaths / KnownFacets / SearchHistory (provenance), ReplyText (reply checks), TermBalancedSearch,
           ConversationStore + TurnResultStore (interfaces, in-memory impls), CallerContext, CurrentState, EarlierTurns
  model/   ConverseModelClient (interface), ConverseSdkModelClient (aws-sdk), ConverseHttpModelClient (http),
           the only package that may touch Bedrock or Spring AI types
  mcp/     McpToolGateway (interface), gateway/GatewayMcpToolGateway (MCP client against the gateway's /mcp)
  config/  security (stateless, actuator gate, GatewayPrivilegesFilter feeding the @PreAuthorize guards), CallerContext argument resolver, request config
  error/   validation error advice, one-line error summaries for logs
resources/prompts/system-prompt.txt   one sentence per line, with {{capabilities}} and {{counts}} placeholders
```

Boundaries enforced or relied on:

- `ArchitectureTest` fails the build if anything outside `ai.model` depends on `org.springframework.ai..` or
  `software.amazon.awssdk..`, so swapping the model provider stays a one-package change.
- Spring AI's own tool execution is turned off (`internal-tool-execution-enabled: false`). The iteration cap, dispatch and error
  shaping are hand-written in `ToolUseLoopService`.
- A tool or MCP failure becomes a model-visible error result and never fails the turn. A model outage (`model_unavailable`) or an
  unreachable tool list (`tools_unavailable`) fails the turn with 503.

## 6. Error contract

| Status | `errorType` | When |
| --- | --- | --- |
| 400 | `invalid_request` (state fields) or bean validation (required fields) | A required field is missing or blank, or `query`/`facets`/`search` is malformed |
| 401 | `unauthorized` | `Authorization` header missing or not a bearer token |
| 403 | (none set by this service) | The caller does not hold `ASSISTED_SEARCH`, or is an open-access caller. Applies to both routes |
| 404 | `turn_not_found` | `GET /chat/{requestId}`: nothing stored, failed, or expired. Also every route when `AI_ENABLED=false` |
| 409 | `turn_in_progress`, `duplicate_in_progress` | The message is still being answered |
| 422 | `request_id_reused` | Same `requestId`, different message or state |
| 500 | `internal_error` | Unexpected failure |
| 503 | `model_unavailable`, `tools_unavailable` | Bedrock call failed, or the gateway's tool list could not be fetched |
