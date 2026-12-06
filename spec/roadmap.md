# Roadmap

## Phase 1: Slack front door backed by tools0

Slices: scaffold + DB; Slack transport (signature, events, hold-open, interactions); MCP client + registry;
agent loop; Slack handler (status, audience, reply, feedback); deploy (Cloud Run, GitHub Actions).

**Gate:** `./mvnw -B verify` green (unit + integration with fake Slack and fake MCP); live check
`ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveZer0Check` answers a question through a real tools0 MCP server and a real
model; boot with `./mvnw spring-boot:run`, `GET /health` shows Database, Model, Slack and each MCP server.

**User test:** point the Zer0 Slack app's Event Subscriptions and Interactivity URLs at Zer0, then @mention it
and DM it: replies come in the thread with sources and working 👍/👎.

## Phase 2: Linear and Trello in Zer0

Create/look up Linear issues and Trello cards from Slack with confirm buttons; remove drafting from tools0.
Corrections in Slack, forwarded to tools0's review queue.

## Phase 3: the rest of the ensemble

MCP servers for sales0, inbox0, data0, ...; per-agent routing; admin page (agents, model, costs, logs).

## Phase 4: agent-to-agent token exchange and agent links (cross-repo P14)

Part of the GST invoice pack; master plan: account0 `spec/roadmap.md` › "GST invoice pack — master cross-repo plan",
P14. Contract: identity.md › contract v1.1.

**Goal:** a tenant admin enables "account0 → inbox0 (Read invoices)" on a new admin page, and account0 can then get a
≤ 300 s `X-Zer0-Identity` for inbox0 (with `act` and `scope`) on behalf of a person who has roles on both agents.

Slices (disjoint):

| Slice | Owns | Depends on |
|---|---|---|
| `exchange` | `identity/TokenExchange.java`, `identity/Delegations.java`, grant dispatch + `/oauth2/revoke` in `web/OidcProviderController.java`, discovery fields, `jti` on ID tokens in `identity/IdentityTokens.java`, `src/main/resources/db/migration/V7__agent_links.sql` | — |
| `links-admin` | `identity/AgentLinks.java`, `web/AgentLinksPageController.java` (+ link from `/admin/t/<tenant>`), `ZER0_AGENT_LINK_SCOPES` in `config/Zer0Properties.java` | `V7` table contract (identity.md) |
| `revocation-hooks` | sign-out-everywhere and membership removal revoke delegations (`identity/SignInService.java`, `identity/Directory.java` — the two call sites only) | `exchange` (`Delegations.revokeAll(user)` signature) |
| `registration-local` | `.env.example`: `ZER0_OIDC_CLIENTS` adds `account0=http://127.0.0.1:3710/auth/zer0/callback;inbox0=http://localhost:3000/auth/zer0/callback`, `ZER0_MCP_SERVERS` adds `account0=http://127.0.0.1:8710/mcp,inbox0=http://127.0.0.1:8001/mcp`; `mcp/AgentRegistry.java` code-only tool list gains `get_invoice_document` | — |
| `tests` | `src/test/java/com/zer0/identity/TokenExchangeTest.java`, `src/test/java/com/zer0/web/AgentLinksPageTest.java` | contracts only |

**Gate:** `./mvnw -B verify && test -f target/surefire-reports/TEST-com.zer0.identity.TokenExchangeTest.xml && test -f
target/surefire-reports/TEST-com.zer0.web.AgentLinksPageTest.xml` (real Postgres test database `zer0_test`).
`TokenExchangeTest` covers every allow/deny rule of contract C.1–C.2: ID token → 12 h delegation, identity → 30 min,
jti reuse, unlinked Slack subject, subject already carrying `act`, wrong client / aud, no role on source, no role on
target, link missing / disabled, scope not allowed, revoked and expired delegation, issued claims (`aud`, `act`,
`scope`, `roles` for the target, `exp ≤ min(iat+300, delegation expiry)`), parameters in the query refused,
client_secret_post refused. `AgentLinksPageTest`: only owners/admins, CSRF, add/enable/disable/scopes, audit log line.
The cross-repo end-to-end check is account0's `./scripts/gate-p14.sh` (local Zer0 + inbox0 + account0).

**User test:** `./mvnw spring-boot:run`; sign in; `/admin/t/smalltech` → give yourself account0 editor and inbox0
viewer; `/admin/t/smalltech/agent-links` → Add link account0 → inbox0, tick "inbox0:invoices.read", Enable. Then
account0 "Collect month" works (account0 roadmap P14); Disable the link → the next "Collect month" says the link is
off.

## Phase 5: register account0 and inbox0 in production (cross-repo P15)

`deploy/deploy.sh`: `MCP_AGENTS` += `account0|https://account0.smalltech.in/mcp`, `inbox0|https://inbox0.smalltech.in/mcp`;
production `ZER0_OIDC_CLIENTS` += `account0=https://account0.smalltech.in/auth/zer0/callback;inbox0=https://inbox0.smalltech.in/auth/zer0/callback`;
secrets `zer0-mcp-token-account0`, `zer0-mcp-token-inbox0`, `zer0-oidc-secret-account0`, `zer0-oidc-secret-inbox0`
(infra `platform_runtime_accounts.tf`). **Gate:** `./mvnw -B verify` + `bash deploy/deploy.sh --step deploy` (dry
run prints both agents in `ZER0_MCP_SERVERS` and the OIDC secrets) + after deploy `GET /health` lists account0 and
inbox0 MCP servers as reachable. **User test:** in Slack "@Zer0 how many invoices do we have for November?" answers
from account0's `month_summary`.
