# Agent standard

Every agent (tools0, sales0, cloud0, router0, chatbot0, account0, inbox0, scraper0, mail0, content0, and any new one) is its own
product: its own repo, language, database and deploy. What Zer0 and people see of an agent is the same everywhere.
This page is that common part. A new agent meets it before it is added to the registry; an existing agent that
differs is a bug.

Status of each agent against this page: the table at the end.

## 1. Registry

Zer0 keeps the one list of agents: [`src/main/resources/agents.json`](../src/main/resources/agents.json). An entry gives the agent's name,
public URL, MCP URL (if it has one), sign-in redirect URIs, and anything Zer0 treats specially (tools only other
agents may call, scopes it offers to other agents).

Adding an agent:

1. Add its entry to `src/main/resources/agents.json`.
2. Add its name to `zer0_agents` in infra (`gcp/ai-agent-boilerplate0/platform_runtime_accounts.tf`): this creates
   Zer0's two secrets for it, `zer0-mcp-token-<name>` (if it has MCP) and `zer0-oidc-secret-<name>`.
3. Put the values in: the same MCP token on the agent (`<APP>_MCP_TOKEN`) and in `zer0-mcp-token-<name>`; the same
   client secret on the agent (`<APP>_ZER0_CLIENT_SECRET`) and in `zer0-oidc-secret-<name>`.
4. Deploy Zer0. Give people roles on `/admin/t/<tenant>`.

Zer0 calls an agent's MCP server only when its token is set, so steps 1 to 3 can be done in any order.

## 2. Sign-in

People sign in to an agent **only through Zer0** (OIDC code + PKCE, `spec/identity.md` contract B). No agent has
its own password, Google or "break-glass" login, and none runs without login in production: an agent with no Zer0
issuer configured refuses to start unless it is clearly on a developer machine. No password columns.

## 3. MCP server

* `POST /mcp` (streamable HTTP). Bearer token `<APP>_MCP_TOKEN`; no token set = MCP off. Every call carries
  `X-Zer0-Identity` (contract A): verify it and act as that person, with their role on the agent.
* Read tools carry `readOnlyHint: true`. Write tools require editor or above; Zer0 shows a Confirm card first.
* Date filters are `from` and `to` (ISO 8601 date or date-time; `to` exclusive).
* List tools take `limit`: default 20, maximum 50. The result has `total` (all matches) and `truncated`
  (`true` when more matched than were returned).
* Every item an agent returns about a thing that has a page carries `url`, a full link into the agent's app.
* Exceptions, kept on purpose:
  * router0's model list: `limit` default 50, up to 200 (there are hundreds of models).
  * cloud0's weekly tools: ISO weeks, `to` included, `limit` counts weeks (default 12, max 60). In cost results
    `total` is the money total, so the match counts are `service_count` / `item_count` / `mover_count`.
  * Rankings (cloud0 `get_top_movers`) keep a small default (5, max 20).
  * Where `total` used to be a sum (chatbot0 `get_chat_activity`, router0 usage), the sums are now `totals`.
* A tool refuses arguments it does not declare, or names the new argument, so an old name (`since`, `date_from`)
  never silently returns unfiltered results.

## 4. Health

`GET /health`, public, no login, cheap enough for a probe:

```json
{"status": "ok", "version": "3f2c1a9"}
```

* `status`: `ok`, or `error` (HTTP 503) when something the agent cannot work without (its database) is down.
* `version`: the deployed commit (short SHA) from `<APP>_VERSION`, set by the deploy; `dev` when unset.
* More fields are allowed. Zer0's registry page shows each agent's status and version.

## 5. Settings

Every setting an agent reads is named `<APP>_<NAME>` (e.g. `SALES0_PUBLIC_URL`), never unprefixed and never a
generic prefix such as `AGENT_`. Common ones:

| Setting | Meaning |
|---|---|
| `<APP>_PUBLIC_URL` | the agent's public base URL, used for every link it gives out |
| `<APP>_MCP_TOKEN` | the bearer token Zer0 uses for MCP |
| `<APP>_ZER0_ISSUER`, `<APP>_ZER0_CLIENT_ID`, `<APP>_ZER0_CLIENT_SECRET` | sign-in through Zer0 |
| `<APP>_VERSION` | the deployed commit, for `/health` |

An old name may be read as a fallback for one release while deploys move over.

## Agents against this page

Kept up to date by the work that changes them (SMA-176, SMA-121, SMA-128, SMA-188).

| Agent | Registry | Zer0-only sign-in | MCP conventions | `/health` | Settings |
|---|---|---|---|---|---|
| tools0 | yes | yes | yes (`TOOLS0_MCP_TOKEN`; old per-tenant DB tokens still accepted) | yes | yes |
| sales0 | yes | yes | yes | yes | yes |
| cloud0 | yes | yes | yes, with the weekly exceptions | yes | yes |
| router0 | yes | yes | yes, with the model-list exception | yes | partly: the gateway still reads `DATABASE_URL`, `JWT_SECRET`, `AES_KEY`, `DB_MAX_CONNS`, `LOG_LEVEL` unprefixed |
| chatbot0 | yes | yes | yes | yes | yes |
| account0 | yes | yes (no-login mode only on a developer machine) | yes | yes | yes |
| inbox0 | yes | yes | yes (`search_mail` `total` is Gmail's estimate) | yes | yes |
| scraper0 | yes | yes | yes | yes | yes |
| code0 | yes | yes (dev login only on a developer machine) | yes (`list_builds` `limit` 20/50 with `total` / `truncated`) | yes (`status`, `version`) | yes |
| mail0 | yes | yes (dev login only on a developer machine) | no MCP server yet (sign-in only) | yes | yes |
| content0 | yes (2026-12-22) | not yet (content0 Phase 3) | not yet (content0 Phase 3) | yes | yes (`CONTENT0_*`) |

State on 2026-12-10. No agent reads an old setting name any more. Every agent's `/health` has an uptime check (infra `monitoring_alerts.tf`).
