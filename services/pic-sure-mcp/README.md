# pic-sure-mcp

`pic-sure-mcp` is the PIC-SURE Model Context Protocol (MCP) server. It lets an MCP client such as Claude Code search the data dictionary, run obfuscated open-access participant counts, and run the caller's own exact, consent-filtered counts with their token. It speaks MCP over stateless Streamable HTTP on `/mcp` and answers every request with a single JSON body, never an SSE stream. It sits behind the gateway, which authenticates the caller and routes `/mcp` here. Each tool call becomes ordinary REST calls back through the gateway (`PICSURE_GATEWAY_URL`), so PSAMA access rules and the gateway audit apply to every operation. The service has no database and no Spring Security.

## Tools

| Tool | Does |
|---|---|
| `search_concepts` | Searches the dictionary by free text. The dictionary ANDs every word with prefix matching, so `search` must describe one concept; `terms` searches for any of up to 10 alternatives, such as synonyms and abbreviations, in one dictionary request (joined with `\|`, with `term_breakdown=true`) and reports which terms match each concept and how many concepts each matches alone. |
| `list_facets` | Lists facet categories, such as study, with concept counts for an optional search. |
| `get_concept` | Gets one concept by dataset and concept path. |
| `get_concepts` | Gets up to 25 concepts by concept path in one call, listing the paths the dictionary does not know in `notFound`. |
| `search_genes` | Checks up to 25 gene names against the genes HPDS holds variants for, as the caller: each as the data spells it, or up to 20 similar names. Names only; fails without a token. |
| `count_participants` | Returns the obfuscated open-access participant count for a query. |
| `cross_count` | Returns obfuscated open-access cross counts for a query. |
| `authorized_count_participants` | Returns the caller's exact, consent-filtered participant count for a query, using their own token. The authorized twin of `count_participants`; fails without a token. |
| `authorized_cross_count` | Returns exact, consent-filtered cross-count cells (CROSS_COUNT, CATEGORICAL_CROSS_COUNT, CONTINUOUS_CROSS_COUNT, or OBSERVATION_CROSS_COUNT, which only this tool serves). The authorized twin of `cross_count`. |
| `authorized_study_counts` | Returns the caller's exact participants per study. Counts by study consent concept when the data has them, otherwise by dataset (see below). Takes no arguments; fails without a token. |
| `get_adapter_code` | Returns Python, R, or bash code the user runs with their own token for exact, consent-filtered results. |

## The channel rule

Query calls go to two fixed paths and nowhere else. A third fixed path, `GET /hpds/auth/search/values`, is read by `GeneClient` for `search_genes`, always for `Gene_with_variant`, and returns gene names only. `OpenQueryClient` posts to `/hpds/open/query/sync` and sends only the four result types the open channel obfuscates (COUNT, CROSS_COUNT, CATEGORICAL_CROSS_COUNT, CONTINUOUS_CROSS_COUNT). `AuthorizedQueryClient`, used only by `authorized_count_participants` and `authorized_cross_count`, posts one of five count result types to the authorized sync path with the caller's own `Authorization` header, so the gateway introspects the caller's token and the query service applies their consents. It sends no other result type, no authorization filters, and no ids, so the service reads exact counts and never rows. No client method exists for the async query endpoints, and no setting or tool argument can select another channel. `ArchitectureTest` pins each path as a constant of its own client class. The dictionary search and facet calls send an empty consent list, the same view the open UI gets, and the concept detail lookups carry no consents field.

`search_concepts` takes an optional `facets` list of `{category, name}` pairs, copied from `list_facets`, and sends them to the dictionary with the search; the dictionary needs only those two fields per facet (the UI sends more). With facets and neither `search` nor `terms` it browses everything in those facets (the dictionary takes an empty search); without facets one of them is required. Each facet narrows every term of a `terms` search. At most 10 facets, each part at most 200 characters.


## Participants per study

`authorized_study_counts` checks for study consents first, when the open channel will list them: its `CROSS_COUNT` is keyed by every concept path under `\_studies_consents\`, so cells besides the root total mean the data has consents, and one exact authorized `CROSS_COUNT` over those paths is the answer (`basis: study_consents`). Do not expect that to fire everywhere. The open backend answers with only the total by default (`AGGREGATE_OBFUSCATION_CROSS_COUNT_TOTAL_ONLY`, on unless changed), which is also all the UI reads, and deployments such as the All-in-One have no consent concepts at all. A lone `\_studies_consents\` cell is a total across studies, not a per-study count, and `cross_count` says so in a `note`. In those cases, and so most of the time, the tool takes the dictionary route: for each `dataset_id` facet it asks the dictionary for up to 25 candidate concepts (a search for subject id, sex, gender and age, or the dictionary's first page if that finds nothing), remembers those paths for an hour, and on every call counts them as the caller and takes the largest exact count per dataset (`basis: dictionary_sample`). This assumes each study is a `dataset_id` facet. The dictionary is open, so the remembered paths do not depend on who asked; no count is cached or used to choose, because counts depend on the caller's consents (and the open channel's counts can be suppressed outright). A dataset count is a lower bound unless one candidate covers everyone; the result carries `totalParticipants`, `matchesTotal` and a note for that.

## Adapter code

Dictionary searches show every study unless the request carries `X-PIC-SURE-Search-Scope: consented`. `pic-sure-ai-service` sends it for a signed-in researcher outside Discover, and `search_concepts`, `list_facets` and the dataset list of `authorized_study_counts` are then limited to that researcher's consents, as Explorer is. `ConsentClient` reads the consents from PSAMA once per login and remembers them for up to an hour. If the lookup fails, nothing is searched. An empty consents list means no limit, because that is what a deployment without a consent model returns; Explorer treats it the same way.

`get_adapter_code` returns Python, R, or bash code that the user runs in their own environment with their own token, read from `PICSURE_TOKEN`. That code returns exact counts, participant rows, or timestamps filtered by the user's consents. The Python and R code use the `picsure` adapters. The bash script calls the authorized async query path with curl and jq, and that path appears in the script only as text: this service never calls it. The only authorized path this service calls itself is the synchronous count path, from `AuthorizedQueryClient`. `MCP_ADAPTER_BASE_URL` must be the bare site URL over `https` (plain `http` only on `localhost` or `127.0.0.1`), with no path, query, fragment, or user info, and startup fails otherwise.

## Environment

| Variable | Required | Purpose |
|---|---|---|
| `PICSURE_GATEWAY_URL` | yes, if `MCP_ENABLED=true` | The gateway's internal base URL, not httpd. Every outbound call goes here. It must be the scheme (`http` or `https`), host, and optional port alone, such as `http://gateway:8080`, with no path, query, fragment, or user info, and startup fails otherwise. |
| `MCP_ENABLED` | no, default `false` | Switch for the service. Unset or `false`, `/mcp` answers 404 to every caller and only the health probes respond. That includes `pic-sure-ai-service`, so the assistant needs both `MCP_ENABLED=true` here and `AI_ENABLED=true` there. Use `true` or `false`: Spring also reads `yes`, `on` and `1` as true and `no`, `off` and `0` as false, and any other value, blank included, fails startup, but `AI_ENABLED` turns the assistant on only for `true`. |
| `MCP_SERVICE_TOKEN` | yes, if `MCP_ENABLED=true` | Shared secret sent as `X-PIC-SURE-MCP-TOKEN` on loop-back calls so the gateway can mark them as MCP and exempt them from rate limiting. Use a long random value. Must match the gateway's value. |
| `PSAMA_URL` | no, default `http://psama:8090` | PSAMA's internal base URL, a bare origin like `PICSURE_GATEWAY_URL`. Asked only for the caller's own consents (`GET /auth/user/me/consents`), when a search is limited to their studies. |
| `MCP_ADAPTER_BASE_URL` | yes, if `MCP_ENABLED=true` | The site's public URL, written into generated adapter code. The adapters add `/picsure/...` themselves, so this is the host alone, such as `https://picsure.example.org`. |
| `MCP_ADAPTER_INCLUDE_CONSENTS` | no, default `false` | Whether generated adapter code passes `include_consents=True`. True on BDC. |
| `MCP_ADAPTER_SUPPORTS_GENOMIC` | no, default `false` | Whether generated adapter code declares genomic support. True where HPDS has genomic data. |
| `MCP_ADAPTER_PYTHON_MIN_VERSION` | no, default `3.0.0` | The oldest `picsure` Python adapter release generated code supports, used in the `install` command `get_adapter_code` returns. |
| `MCP_ADAPTER_R_TAG` | no, default `v3.0.0` | The `pic-sure-r-adapter-hpds` release tag generated R code installs, used in the `install` command `get_adapter_code` returns. |
| `LOGGING_SERVICE_URL` | no | Base URL of the PIC-SURE logging service. Audit events are dropped when unset. |
| `LOGGING_API_KEY` | no | API key for the logging service. |
| `SERVER_PORT` | no, default `8080` | HTTP port. |

Only `/actuator/health` is exposed, and the container health check uses `/actuator/health/liveness`.

## Running locally

Build the module and the libraries it depends on, then start the jar:

```bash
mvn -pl services/pic-sure-mcp -am install
PICSURE_GATEWAY_URL=http://localhost:8080 \
MCP_ENABLED=true \
MCP_SERVICE_TOKEN=local-mcp-token \
MCP_ADAPTER_BASE_URL=https://localhost \
SERVER_PORT=8090 \
java -jar services/pic-sure-mcp/target/pic-sure-mcp-*.jar
```

Check that it answers. The gateway normally sets `X-User-Id` and `X-User-Privileges`; this direct probe stands in for it, and
without them the service answers 403:

```bash
curl -s http://localhost:8090/mcp \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'X-User-Id: local-test' \
  -H 'X-User-Privileges: PIC_SURE_MCP' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}'
```

## Connecting a client

Users connect through the gateway's public `/mcp` route with their PIC-SURE token:

```bash
claude mcp add --transport http picsure https://<picsure-host>/picsure/mcp --header "Authorization: Bearer $PICSURE_TOKEN"
```

## Who may use it

`/mcp` needs the `PIC_SURE_MCP` privilege. Two checks enforce it:

1. The gateway introspects the token with PSAMA, whose `AR_MCP_REQUESTS` rule (`^/mcp$`) admits only users holding `PIC_SURE_MCP`.
2. This service re-checks the `X-User-Privileges` header the gateway forwards (`McpAccessFilter`, on `/mcp` only, so the health probes stay open) and answers **403** when the privilege is missing. It validates no token itself, so it must be reachable only through the gateway.

The privilege is granted deliberately, not to every user: the Baseline and BDC migrations give it to `Admin` and `PIC-SURE Top Admin` only. Add it to any other role that should connect a local agent.

- **Open-access (unauthenticated) callers get 403.** They carry a user id but no privileges, so there is no tokenless MCP, and leaving the `Authorization` header off no longer works.
- **`ASSISTED_SEARCH` does not grant MCP.** The assistant keeps counts inside the deployment boundary; a user who could also connect their own model here could pull the same counts onto a local machine.
- **`pic-sure-ai-service` is admitted without the privilege.** Its `/mcp` calls carry the shared secret `X-PIC-SURE-AI-TOKEN`. The gateway verifies it (`AiServiceCallerFilter`, with `AI_SERVICE_TOKEN` and `AI_SERVICE_TOKEN_PREVIOUS` for rotation), tells PSAMA the caller (`Caller: ai-service`) so the user must hold `ASSISTED_SEARCH` instead, and forwards `X-Client-Type: ai-service`, which this service accepts in place of the privilege only when the forwarded user privileges include `ASSISTED_SEARCH`, so API-key and open-access callers are refused even with the AI credential. The gateway strips a client-supplied token or `ai-service` client type, so a client cannot claim it.
