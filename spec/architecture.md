# Architecture

## Stack

Java 25, Spring Boot 4.1 (web MVC, JDBC, Flyway), PostgreSQL. Same stack as tools0 (binding choice by the user,
2026-12-01), so code and operations are shared. No Slack SDK: Zer0 calls the few Slack Web API methods it needs
with the JDK HTTP client and Gson. LLM: Anthropic Java SDK (default) or any OpenAI-compatible endpoint
(e.g. router0), both behind one `LlmClient` interface copied from tools0. JWTs (RS256 signing, JWKS, verifying
Google's ID tokens): Nimbus JOSE + JWT. No Spring Security: the OIDC provider, Google sign-in, sessions and CSRF
are a small implementation in `identity/` and `web/` (spec/identity.md), covered by integration tests.

## Layout

```
src/main/java/com/zer0/
  Zer0Application.java
  config/       Zer0Properties (all ZER0_* settings), DatabaseBootstrap (create the DB on first boot)
  slack/        SlackSignature, SlackApi (Web API over HTTP), SlackEventsController (/slack/events,
                /slack/interactions, hold-open), AudienceBuilder, ReplyRenderer, SlackHandler,
                AskerAccess (Slack user -> tenant, linked Zer0 user, agent roles; mints X-Zer0-Identity)
                AgentNotifier (an agent's notification as a Slack DM: recipient checks, plain-text rendering, dedupe)
  identity/     Directory (tenants, people, memberships, roles, invites, Slack links), SignInService,
                GoogleSignIn, WebSessions (cookie sessions, CSRF, sign-in state), OidcClients, AuthCodes,
                SigningKeys, IdentityTokens, Roles, Secrets
  mcp/          McpClient (Streamable HTTP, JSON responses), AgentRegistry (configured MCP servers)
  agent/        LlmClient + Anthropic/OpenAI-compatible clients, Zer0Agent (tool loop), SystemPrompt
  log/          ConversationLog (threads, turns and ratings in Postgres; the queries behind /admin), Budget
  web/          HealthController, AdminController (/admin/turns, /admin/feedback/summary), AuthController
                (/login, Google callback, /logout), OidcProviderController (discovery, JWKS, authorize, token),
                MeController (/me, invitations), SlackLinkController (/link/slack), AdminPagesController (/admin
                pages), AgentNotifyController (POST /api/agents/notify), Html, WebAuth, SecurityHeadersFilter,
                AppHeadersInterceptor, StaticSite + StaticSiteController (the website)
src/main/resources/db/migration/   Flyway V1..
web/            git submodule smallTechOrg/zer0-frontend-web: the zer0.smalltech.in website (Next.js app in web/code)
```

## Request flow

1. Slack POSTs an event. The signature is checked on the raw bytes (5-minute window). URL verification is
   answered. A known event id is answered 200 at once.
2. On Cloud Run (request-based CPU) the request is **held open** until the reply is posted (up to
   `ZER0_SLACK_HOLD_OPEN_SECONDS`, default 280); Slack's retries of an event already in flight are dropped.
3. `SlackHandler` resolves the asker (`AskerAccess`: workspace → tenant, Slack user → Zer0 user by profile email,
   agent roles), posts a status message in the thread, builds the audience, loads the thread's history and runs
   `Zer0Agent`. (Slack users are linked to Zer0 accounts by a one-time link, `SlackLinkController`, or all at once by an owner,
   `SlackMembers`.)
4. `Zer0Agent` offers the model the tools of the agents the asker has at least `viewer` on, minus the arguments
   Zer0 fills in itself (`audience`, `conversation`, `asker_slack_id`). It calls tools until the model writes its
   reply (max `ZER0_AGENT_MAX_STEPS`); each call carries a fresh `X-Zer0-Identity` JWT for that agent.
5. The status message is replaced by the reply, sources and feedback buttons; the turn is logged.

## Identity hub

Zer0 signs people in with Google, keeps tenants, members and per-agent roles, is the OIDC provider of the agents'
web sign-in and sends a signed identity with every agent call. Contract, tables, endpoints, pages and rollout:
`spec/identity.md`.

## Website

zer0.smalltech.in is one Cloud Run service: the Zer0 app and the website. The website's code lives in
smallTechOrg/zer0-frontend-web and is pinned as the submodule `web/` (bumped by hand or by `bump-site.yml`). Formerly
it was published from that repo to GitHub Pages; that deployment is retired once DNS points at Cloud Run.

- **Build:** the Dockerfile's `web` stage (node:22.16.0, the version the Pages workflow used) runs `npm ci` and
  `npx next build` in `web/code` (`output: "export"`) and fails with a clear message when the submodule is not
  checked out. `web/code/out` is copied to `src/main/resources/site` before `mvn package`, so it is in the jar at
  `classpath:/site/`. Build arg `NEXT_PUBLIC_API_URL` (default empty: nothing in the current site reads it). Maven
  and the tests never need Node.
- **Location:** `ZER0_SITE_LOCATION` (default `classpath:/site/`; e.g. `file:web/code/out/` locally). Missing or empty:
  the app runs without pages (`/` is the short sign-in page, other unknown paths a plain 404). `StaticSite` lists the
  files once at start; a request can only reach a listed file.
- **Routing:** `StaticSiteController` maps `GET /**`, the least specific pattern, so every app route wins. Rules as
  GitHub Pages for a Next export: `/` → index.html; `/x` → file `x`, else `x.html`, else 301 to `/x/` when
  `x/index.html` exists; `/x/` → `x/index.html`, else `x.html`; anything else → 404.html, status 404. `GET /` is also
  in `StaticSiteController`: signed in → `/me` (as before), otherwise the site's home.
- **Paths.** Site: `/`, `/about`, `/pricing`, `/industry`, `/sales`, `/support`, `/signup`, `/embed` and `/dashboard`,
  `/dashboard/d` (both forward to chatbot0), `/404`, the `.txt` RSC payloads, `/_next/**`, `/embed.js`,
  `/st-analytics.js`, `/icon.svg`, `/favicon.ico`, `/apple-icon.png`, `/opengraph-image`, `/sitemap.xml`,
  `/robots.txt`, `/logo*.svg`, `/send.svg`, `/google6770a8f1244f6a6a.html` (Search Console). App: `/login`,
  `/logout`, `/me`, `/me/invites/*`, `/admin/**` (pages, `/admin/turns`, `/admin/feedback/summary`),
  `/oauth2/authorize`, `/oauth2/token`, `/api/agents/notify`, `/.well-known/openid-configuration`, `/.well-known/jwks.json`,
  `/auth/google/callback`, `/link/slack`, `/slack/events`, `/slack/interactions`, `/health`, `/error`. No actuator.
  The only shared path is `/` (handled as above). A GET on a POST-only app path gets the site's 404.
- **Headers:** every response: `X-Content-Type-Options: nosniff`, HSTS on HTTPS (`SecurityHeadersFilter`). App
  routes also get `X-Frame-Options: DENY` and `Referrer-Policy: no-referrer` (`AppHeadersInterceptor`), and their
  HTML pages a strict CSP with `frame-ancestors 'none'` (`Html`). The website gets nothing more, as on GitHub Pages
  (no CSP, framable). Cache: `/_next/static/**` one year, immutable (content-hashed names); pages (`.html`, `.txt`)
  60 s; other files 10 minutes (as GitHub Pages); the 404 page `no-cache`. `Last-Modified` and 304s; gzip
  (`server.compression`).

## Agent notifications

Agents registered as OIDC clients (code0 first) send `POST /api/agents/notify` with their client credentials; Zer0
checks the recipient's membership and role, and sends a Slack DM to their linked Slack account(s). Contract, checks,
rendering and dedupe: `spec/identity.md` ("Agent notifications").

## Admin endpoints (read-only)

The database is on a private network, so the owner reads recent turns and ratings over HTTP. Both need either
`Authorization: Bearer <ZER0_ADMIN_TOKEN>` (scripts; compared in constant time; an empty setting disables this
path) or a Zer0 sign-in as owner or admin of the default tenant (browsers). Otherwise 401. Nothing is written, and
the token is never logged. The HTML admin pages (`/admin`) are described in `spec/identity.md`.

- `GET /admin/turns?limit=50&rating=up|down|none&since=<ISO date or date-time>`: newest first (limit 1..200). Each
  turn: `id`, `time`, `askerSlackId`, `channelKind` (`dm` / `private` / `public` / `unknown`), `question`, `reply`
  (cut at 4000 characters, then `replyTruncated`), `outcome`, `tools` (`agent`, `name`, `error`, `durationMs`, from
  `turn.tool_calls`), `inputTokens`, `outputTokens`, `costUsd`, `agentCostUsd`, `durationMs`, `error`, `ratings`
  (`userId`, `rating`, `time`).
- `GET /admin/feedback/summary`: `last7Days` and `last30Days` (by the time of the rating), each with `up`, `down`
  and `byAgent` (every agent called in the rated turn; `(no agent)` when none was).

## Conventions

- Config only from the environment (`ZER0_*`), documented in `.env.example`. Secrets and tokens never logged; logs
  name people by Zer0 user id.
- Every Slack call failure degrades to "shared knowledge only" for the audience, never to more access.
- Tests: JUnit 5, real Postgres test database (`zer0_test`), fake Slack, fake MCP and fake Google servers over local
  HTTP.
