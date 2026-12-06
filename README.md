# zer0

The master agent, able to interface with all the Zer0 ensemble of agents.

Zer0 is smallTech's assistant in Slack. People @mention it or DM it; it answers by calling the other agents of
the ensemble over **MCP**. Phase 1 talks to **tools0** (company documentation: Google Drive, Gmail, Grain, Slack
history, Linear, Trello). See `spec/` for the design and the roadmap.

## How it works

1. Slack sends an event to `/slack/events` (signed; verified on the raw bytes).
2. Zer0 posts "Thinking…" in the thread, works out **who will see the reply** (DM: the asker; private channel:
   every human member; public channel: nobody, so shared knowledge only), and runs its agent.
3. The agent (Claude, or any OpenAI-compatible model such as router0) calls agent tools such as
   `tools0__ask_docs`. The audience, the thread and the asker are filled in by Zer0's code, never by the model,
   so private documents follow the same rules as before.
4. The reply replaces "Thinking…", with tools0's sources and 👍/👎 buttons (forwarded to tools0 as feedback).
   Every question, reply, tool call and cost is logged in Postgres.

Zer0 is also the **identity hub** (`spec/identity.md`): one Google sign-in for Zer0 and every agent. It keeps
tenants (smallTech is the first), members and per-agent roles (viewer / editor / admin), signs the agents' users in
over OpenID Connect, and sends a signed `X-Zer0-Identity` token with every agent call. The model is offered only
the agents the asker has a role for.

Zer0 also serves the **website** at https://zer0.smalltech.in (below): one service for the site and the app.

## Run locally

Requirements: Java 25, PostgreSQL (`createdb zer0 && createdb zer0_test`), a running tools0.
Clone with `git clone --recurse-submodules` (or run `git submodule update --init` once) to get the website in `web/`;
the app and its tests work without it.

```bash
cp .env.example .env        # fill in the model key and tools0's MCP token (tools0 -> Admin -> Agents -> Create token)
./mvnw spring-boot:run      # http://localhost:8090/health?detail=1
```

Slack can only reach a public URL, so for Slack itself use the hosted service (below).

## Website (zer0.smalltech.in)

The site is a static Next.js export. Its code stays in
[smallTechOrg/zer0-frontend-web](https://github.com/smallTechOrg/zer0-frontend-web) (Next app in `code/`) and is
pinned here as the git submodule `web/`. The Docker build compiles it (Node 22.16.0, `npm ci`, `npx next build`) and
puts `web/code/out` in the jar; Zer0 serves it like GitHub Pages did (`/about` → about.html, unknown paths → the
site's 404 page with status 404). App routes (`/login`, `/me`, `/admin/**`, `/oauth2/**`, `/.well-known/**`,
`/auth/google/callback`, `/link/slack`, `/slack/**`, `/health`) always win; `/` is the site's home, or `/me` for
someone signed in. Details: `spec/architecture.md` (Website).

```bash
cd web/code && npm ci && npm run dev               # work on the site with hot reload: http://localhost:3000
(cd web/code && npx next build)                     # or build it and see it through Zer0 (same routing/headers):
ZER0_SITE_LOCATION=file:web/code/out/ ./mvnw spring-boot:run      # http://localhost:8090/
```

**Updating the site:** change it in zer0-frontend-web (PR to its main), then bump the submodule here and deploy:
`git -C web pull origin main && git add web && git commit -m "Bump site"`, or run Actions → **Bump site**
(`gh workflow run bump-site.yml`), which opens a PR "Bump site to <sha>". zer0-frontend-web can trigger it on push with
`gh api repos/smallTechOrg/zer0/dispatches -f event_type=site-updated` using a token with Contents: write on this
repo (its own `GITHUB_TOKEN` cannot; not set up yet).

`NEXT_PUBLIC_API_URL` is a Docker build arg (default empty). Only the old chat widget and leads dashboard read it,
and they moved to chatbot0; the live GitHub Pages build had no value in it. `gcloud run deploy --source .` cannot
pass build args, so set a non-empty default in the Dockerfile if a page ever needs it again.

**Cutover:** map the domain (`DOMAIN=zer0.smalltech.in deploy/deploy.sh --apply --step domain`, then the DNS CNAME
`zer0` → `ghs.googlehosted.com.`), set `ZER0_PUBLIC_URL=https://zer0.smalltech.in` (and add
`https://zer0.smalltech.in/auth/google/callback` to the Google OAuth client and the agents' issuer settings). Once DNS
has moved, **zer0-frontend-web's GitHub Pages deployment is retired**: remove its Pages site/CNAME and its
`publish.yml` so the repo is source only.

## Test

```bash
./mvnw -B verify                                  # unit + integration (fake Slack, fake MCP server, scripted model)
set -a; . ./.env; set +a; ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveZer0Check   # real model + real tools0
```

## Deploy (Cloud Run, via GitHub Actions)

Same pattern as tools0: Cloud Run service `zer0` in `ai-agent-boilerplate0`, one instance always on (it is every agent's sign-in), database `zer0` on the
shared Cloud SQL instance `ai-agent-db` (created by the app on first boot as role `zer0_app`). It runs as
`zer0-run`, which can read only its own secrets. Secrets live in **Secret Manager**, named after the setting in lower case
with dashes (`ZER0_SLACK_BOT_TOKEN` -> `zer0-slack-bot-token`); rotate one by adding a version and redeploying. Other
settings are variables of the GitHub environment `production`:

| Name | Kind | What |
|---|---|---|
| `ZER0_SLACK_BOT_TOKEN` | Secret Manager | the Zer0 Slack app's bot token (`xoxb-`) |
| `ZER0_SLACK_SIGNING_SECRET` | Secret Manager | Slack app → Basic Information → Signing Secret |
| `ZER0_ANTHROPIC_API_KEY` | Secret Manager | or `ZER0_LLM_BASE_URL` + `ZER0_LLM_MODEL` (variables) + `ZER0_LLM_API_KEY` (GitHub secret) |
| `ZER0_MCP_TOKEN_TOOLS0` | Secret Manager | created on hosted tools0's Admin → Agents page |
| `ZER0_MCP_TOKEN_SALES0`, `_CLOUD0`, `_ROUTER0`, `_CHATBOT0`, `_ACCOUNT0`, `_INBOX0` | Secret Manager, optional | the value set as that agent's MCP token on its Cloud Run service (account0: `account0-mcp-token`; inbox0: `inbox0-mcp-token-zer0`); an agent is added to Zer0 only when its secret has a value (an empty Terraform-created container is skipped) |
| `ZER0_AGENT_USERS_<NAME>` (e.g. `ZER0_AGENT_USERS_SALES0`) | variable, optional | **bootstrap fallback**: used only while the Slack workspace's tenant has no owner yet; comma-separated Slack user ids who may use that agent, unset = everyone. Once the tenant has an owner, agent roles decide |
| `ZER0_ADMIN_TOKEN` | Secret Manager, optional | bearer token for scripts on the read-only `/admin/turns` and `/admin/feedback/summary` (below), e.g. `openssl rand -hex 32`; unset = only an admin sign-in opens them |
| `ZER0_PUBLIC_URL` | variable, optional | Zer0's public base URL: token issuer, links, Google redirect `<url>/auth/google/callback`. Default (deploy) the Cloud Run URL |
| `ZER0_GOOGLE_CLIENT_ID` | variable, optional | Google OAuth client (Web application) for signing in to Zer0. Setting it turns Google sign-in on and makes the next one required |
| `ZER0_GOOGLE_CLIENT_SECRET` | Secret Manager | that client's secret |
| `ZER0_SIGNING_KEY` | Secret Manager, **required** | PKCS#8 RSA private key (PEM, ≥ 2048 bits) that signs every token: `openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048`. Unset = an ephemeral key per start, allowed only when `ZER0_PUBLIC_URL` is localhost (else Zer0 does not start) |
| `ZER0_SIGNING_KEY_ID` | variable, optional | the key's `kid`; default its JWK thumbprint. Change it with the key |
| `ZER0_DEFAULT_TENANT` | variable, optional | default `smalltech`: the tenant the first Slack workspace seen and the bootstrap owners belong to |
| `ZER0_BOOTSTRAP_OWNERS` | variable, optional | comma-separated Google emails; the first to sign in becomes owner of the default tenant, only while it has never had an owner |
| `ZER0_OPERATORS` | variable, optional | comma-separated Google emails of Zer0's operators: they set tenants' auto-join domains and manage OIDC clients (bootstrap owners who own the default tenant are operators too) |
| `ZER0_OIDC_CLIENTS` | variable, optional | the agents as OIDC clients: `sales0=https://sales0.smalltech.in/auth/zer0/callback;tools0=...` (exact redirect URIs, several separated by spaces). `deploy/deploy.sh` adds `account0=https://account0.smalltech.in/auth/zer0/callback;inbox0=https://inbox0.smalltech.in/auth/zer0/callback` when the variable does not name them; clients left out stay, managed on the admin page |
| `ZER0_AGENT_LINK_SCOPES` | variable, optional | scopes each target agent offers on the agent-links page; deploy default `inbox0=inbox0:invoices.read` (account0 → inbox0) |
| `ZER0_OIDC_SECRET_<NAME>` (e.g. `ZER0_OIDC_SECRET_SALES0`, `_ACCOUNT0`, `_INBOX0`) | Secret Manager, optional | that client's secret, at least 32 characters (same value as `<AGENT>_ZER0_CLIENT_SECRET` on the agent: `account0-zer0-client-secret`, `inbox0-zer0-client-secret`); unset = generated on Zer0's admin page (shown once) |
| `ZER0_DATABASE_PASSWORD` | Secret Manager | generated once; to rotate: add a version, then `ZER0_DATABASE_PASSWORD=<new> deploy/deploy.sh --apply --step db-user` and deploy |
| `ZER0_MCP_SERVERS` | variable, optional | default `tools0=https://tools0.smalltech.in/mcp` plus each agent above whose token is set, on its own domain: `https://sales0.smalltech.in/mcp`, `https://cloud0.smalltech.in/mcp`, `https://api.router0.smalltech.in/mcp`, `https://chatbot0.smalltech.in/mcp`, `https://account0.smalltech.in/mcp`, `https://inbox0.smalltech.in/mcp`. Setting this variable replaces that default. Never a Cloud Run `run.app` URL |

One-time, by someone with IAM rights: `deploy/deploy.sh --apply --step wif`, then `--step db-user`, . The service is reached at
`https://zer0.smalltech.in` (Cloud Run domain mapping; the `run.app` URL is turned off)
(above).
Deploy: GitHub → Actions → Deploy → Run workflow (or `gh workflow run deploy.yml --ref <branch>`). The workflow
checks out the `web/` submodule; `deploy/deploy.sh --apply` runs `git submodule update --init --recursive` itself
and refuses to deploy without `web/code`.

**account0 and inbox0 (P15):** Terraform (infra `platform_runtime_accounts.tf`) creates the empty containers
`zer0-mcp-token-account0`, `zer0-mcp-token-inbox0`, `zer0-oidc-secret-account0`, `zer0-oidc-secret-inbox0`. Add a
version to each (same values as `account0-mcp-token`, `inbox0-mcp-token-zer0`, `account0-zer0-client-secret`,
`inbox0-zer0-client-secret`), then deploy; until then a deploy skips them. A dry run (`bash deploy/deploy.sh --step
deploy`) prints the MCP servers, the OIDC client names and which secrets have a value. After the deploy, `GET /health`
lists account0 and inbox0, and on `/admin/t/smalltech/agent-links` an owner adds account0 → inbox0 with
`inbox0:invoices.read` and enables it.

## Sign-in, tenants and roles

- `/login` signs in to Zer0 with Google; `/me` shows your organisations, roles, invitations (accept / decline) and
  linked Slack accounts;
  `/logout` signs out of Zer0 (each agent keeps its own session).
- `/admin` (tenant owners and admins): members, invites, organisation roles, the person × agent role grid, the
  Google domain for auto-join and the default agent roles. Owners of the default tenant also manage the agents'
  OIDC clients there (redirect URIs, rotate secret, shown once).
- Agents sign people in through `/.well-known/openid-configuration` (authorization code + PKCE). Contract and
  implementation: `spec/identity.md`. Agent-to-agent calls: "Agent links (v1.1)" below.

**First rollout:** create a Google OAuth client (Web application) with the authorized redirect URI
`https://zer0.smalltech.in/auth/google/callback`, set `ZER0_GOOGLE_CLIENT_ID`,
`ZER0_GOOGLE_CLIENT_SECRET`, `ZER0_SIGNING_KEY` and `ZER0_BOOTSTRAP_OWNERS`, deploy, sign in at `/login`, then
grant agent roles on `/admin`. Until that first owner signs in, Slack access works as before
(`ZER0_AGENT_USERS_<NAME>`); from then on, roles decide. Each person links their Slack user once through the
one-time link Zer0 sends them privately in Slack (confirmed after Google sign-in with the same email as their Slack
profile; needs the bot scope `users:read.email`, in `slack/manifest.yml`), or an owner links every member of the
workspace in the organisation's domain at once with "Link all Slack workspace members" on `/admin/t/<tenant>`
(re-run it when people join). Until then, people of the tenant's domain
whom Zer0 does not know yet get only the default roles; invitations are accepted on `/me`.

## Agent links (v1.1)

An agent can call **another agent for a person** (first use: account0 → inbox0 for the GST invoice pack), sanctioned
by Zer0 (`spec/identity.md` › contract v1.1):

- The calling agent exchanges the person's ID token (at sign-in; 12 h) or `X-Zer0-Identity` (30 min) for an opaque
  `z0d_…` delegation at `POST /oauth2/token` (`grant_type=urn:ietf:params:oauth:grant-type:token-exchange`,
  `client_secret_basic`), then exchanges the delegation for a ≤ 300 s `X-Zer0-Identity` for the target agent with
  `act` (the caller) and `scope`. `POST /oauth2/revoke` revokes a delegation; signing out of Zer0 and losing a
  membership revoke them too.
- Zer0 issues the identity only while the person is a member with a role on **both** agents and a tenant owner/admin
  has enabled the link with the requested scopes: `/admin/t/<tenant>/agent-links` → **Add link** (source → target,
  from the OIDC clients that are also MCP agents), tick the scopes (`ZER0_AGENT_LINK_SCOPES`, default
  `inbox0=inbox0:invoices.read`), **Enable**. Every exchange logs one `token_exchange …` line; every link change one
  `agent_link_change …` line.

**Local run (P14):** in `.env` add account0 and inbox0 to `ZER0_OIDC_CLIENTS` and `ZER0_MCP_SERVERS` (commented
examples in `.env.example`, with `ZER0_OIDC_SECRET_ACCOUNT0/INBOX0` = each agent's `<AGENT>_ZER0_CLIENT_SECRET` and
`ZER0_MCP_TOKEN_ACCOUNT0/INBOX0` = each agent's MCP token), then `./mvnw spring-boot:run`, sign in at
http://localhost:8090/login, on `/admin/t/smalltech` give yourself account0 editor and inbox0 viewer, and on
`/admin/t/smalltech/agent-links` add account0 → inbox0, tick `inbox0:invoices.read` and Enable. account0's
"Collect month" then works; Disable the link and the next one says the link is off.

## Recent turns and ratings

The database is on a private network, so the owner reads the log over HTTP. Both endpoints are read-only JSON:
scripts send `Authorization: Bearer $ZER0_ADMIN_TOKEN`; in a browser, a Zer0 sign-in as owner or admin of the
default tenant also works. Otherwise they answer 401. Answers contain people's questions and Zer0's replies, so
keep the token secret.

```bash
B=https://zer0.smalltech.in; H="Authorization: Bearer $ZER0_ADMIN_TOKEN"
curl -s -H "$H" "$B/admin/turns?limit=20&rating=down&since=2026-12-01"   # newest first; limit 1-200, default 50
curl -s -H "$H" "$B/admin/feedback/summary"                              # 👍/👎 in the last 7 and 30 days, per agent
```

`rating` is `up`, `down` or `none` (no rating yet); `since` is a date or a date-time with offset. A reply over
4000 characters is cut, with `replyTruncated: true`.

**Slack cutover:** the Slack app formerly called tools0 is now Zer0. Paste `slack/manifest.yml` into its App
Manifest (request URLs point at Zer0) and reinstall. tools0 then stops receiving Slack events and serves Zer0 over
MCP only; it keeps reading Slack history with the same bot token.
