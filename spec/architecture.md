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
                AskerAccess (Slack user -> tenant, linked Zer0 user, agent roles; mints X-Zer0-Identity),
                AgentNotifier (an agent's notification as a Slack DM: recipient checks, plain-text rendering, dedupe),
                Addressing (Phase 6: reply / silent / 👀 rules), ChannelSettings (Phase 6: On / Quiet / Off,
                quiet threads, intro posted)
  memory/       (Phase 8) ChannelMessages, NoiseFilter, Backfill, ChannelBriefs, ChannelFeedback, BackgroundBudget
  proactive/    (Phase 9) ProactiveReplies, TrackedItems, Nudges, Roundups
  identity/     Directory (tenants, people, memberships, roles, invites, Slack links), SignInService,
                GoogleSignIn, WebSessions (cookie sessions, CSRF, sign-in state), OidcClients, AuthCodes,
                SigningKeys, IdentityTokens, Roles, Secrets
  mcp/          McpClient (Streamable HTTP, JSON responses), AgentRegistry (configured MCP servers)
  agent/        LlmClient + Anthropic/OpenAI-compatible clients, Zer0Agent (tool loop), SystemPrompt,
                AddressClassifier (Phase 6: judged messages), RoutingLlmClient + ModelSettings (Phase 7: runtime
                model choice)
  log/          ConversationLog (threads, turns and ratings in Postgres; the queries behind /admin), Budget
  web/          HealthController, AdminController (/admin/turns, /admin/feedback/summary), AuthController
                (/login, Google callback, /logout), OidcProviderController (discovery, JWKS, authorize, token),
                MeController (/me, invitations), SlackLinkController (/link/slack), AdminPagesController (/admin
                pages), AgentNotifyController (POST /api/agents/notify), Html, WebAuth, SecurityHeadersFilter, AppHeadersInterceptor, StaticSite +
                StaticSiteController (the website), ChannelsPageController (Phase 6: /admin/t/<tenant>/channels),
                ModelsPageController (Phase 7: /admin/models), TickController (Phase 8: POST /internal/tick)
src/main/resources/db/migration/   Flyway V1..V16; agent notifications add V17 (see "Slack teammate (SMA-191)")
slack/manifest.yml                 the Slack app manifest (scopes, events); pasted by hand in Slack
web/            git submodule smallTechOrg/zer0-frontend-web: the zer0.smalltech.in website (Next.js app in web/code)
```

## Request flow

1. Slack POSTs an event. The signature is checked on the raw bytes (5-minute window). URL verification is
   answered. A known event id is answered 200 at once.
2. On Cloud Run (request-based CPU) the request is **held open** until the reply is posted (up to
   `ZER0_SLACK_HOLD_OPEN_SECONDS`, default 280); Slack's retries of an event already in flight are dropped.
3. **Is it for Zer0? (Phase 6)** `SlackHandler` builds the input for `Addressing.decide` (event type, DM or not,
   text, thread, whether Zer0 has posted in the thread, the thread's last 8 messages from `conversations.replies`,
   the channel's mode and the thread's quiet flag from `ChannelSettings`). The rules (spec/slack-teammate.md) give
   REPLY, SILENT, EYES, QUIET / UNQUIET, OFF, HINT or JUDGE. JUDGE calls `AddressClassifier` (one cheap model call,
   spec/agent.md) which turns into REPLY, SILENT or EYES. Only REPLY continues to step 4. EYES adds the 👀 reaction;
   QUIET / UNQUIET updates `ChannelSettings` and posts the one-line acknowledgement; OFF posts the private note to an
   @mention. Decisions on messages in Zer0's reach are logged as turns with the judgement's tokens and cost. From
   Phase 8 every channel message is stored (`ChannelMessages`) before this step, and from Phase 9 a SILENT message
   may be handed to `ProactiveReplies`. A `member_joined_channel` event for Zer0 itself posts the intro once.
4. `SlackHandler` resolves the asker (`AskerAccess`: workspace → tenant, Slack user → Zer0 user by profile email,
   agent roles), posts a status message in the thread, builds the audience, loads the thread's history and runs
   `Zer0Agent`. (Slack users are linked to Zer0 accounts by a one-time link, `SlackLinkController`, or all at once by an owner,
   `SlackMembers`.)
5. `Zer0Agent` offers the model the tools of the agents the asker has at least `viewer` on, minus the arguments
   Zer0 fills in itself (`audience`, `conversation`, `asker_slack_id`). It calls tools until the model writes its
   reply (max `ZER0_AGENT_MAX_STEPS`); each call carries a fresh `X-Zer0-Identity` JWT for that agent.
6. The status message is replaced by the reply, sources and feedback buttons; the turn is logged.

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

## Slack teammate (SMA-191)

Behaviour: spec/slack-teammate.md. Model design: spec/agent.md › "Slack teammate (SMA-191)". Phases 6–9:
spec/roadmap.md.

### Tables

- **V8__channel_manners.sql (Phase 6)**
  - `channel_setting`: `channel_id` TEXT PK, `team_id` TEXT, `name` TEXT (last seen), `mode` TEXT NOT NULL DEFAULT
    'on' CHECK (mode IN ('on','quiet','off')), `mode_set_by` TEXT (Slack user id, or `zer0:<user id>` from the admin
    page), `mode_set_at` TIMESTAMPTZ, `introduced_at` TIMESTAMPTZ, `created_at` TIMESTAMPTZ DEFAULT now(). A row is
    created the first time Zer0 hears from a channel or joins it.
  - `quiet_thread`: (`channel_id`, `thread_ts`) PK, `set_by` TEXT, `created_at` TIMESTAMPTZ DEFAULT now(). A row means
    the thread is quiet; unquiet deletes it.
  - `turn.outcome` gains the values `SILENT`, `EYES`, `QUIET`, `OFF` (TEXT, no constraint today; the column comment
    is updated). `ConversationLog.history` and `latestAgentTurn` already read only `REPLIED` turns.
- **V9__batch_confirm.sql (Phase 7):** `pending_call` + `decided_by` TEXT (Slack user who pressed), `position` INT
  (order in the batch). The batch is all `pending_call` rows of one `turn_id`; the buttons carry the turn id.
- **V10__model_settings.sql (Phase 7):** `app_setting`: `key` TEXT PK, `value` TEXT NOT NULL, `updated_by` TEXT,
  `updated_at` TIMESTAMPTZ. Keys: `model.default` (default `ZER0_LLM_MODEL`, claude-haiku-5-5), `model.reasoning`
  (default claude-sonnet-5-5; `none` allowed), `model.escalate_after_rounds` (default 2), `price.<model>.in`,
  `price.<model>.out` (USD per million tokens).
- **V11__channel_memory.sql (Phase 8)**
  - `slack_message`: (`channel_id`, `ts`) PK, `thread_ts` TEXT, `user_id` TEXT, `bot_id` TEXT, `subtype` TEXT, `text`
    TEXT, `noise` BOOLEAN NOT NULL, `edited_at` TIMESTAMPTZ, `created_at` TIMESTAMPTZ (from `ts`). Index (`channel_id`,
    `thread_ts`, `ts`) and (`created_at`).
  - `channel_brief`: `channel_id` TEXT PK (a DM channel id for DM memory), `kind` TEXT ('channel' | 'dm'), `brief`
    JSONB, `text` TEXT, `last_ts` TEXT (newest message included), `updated_at` TIMESTAMPTZ.
  - `zer0_reaction`: (`channel_id`, `message_ts`, `user_id`, `reaction`) PK, `turn_id` BIGINT NULL, `created_at`.
  - `background_spend`: `id` BIGSERIAL, `kind` TEXT ('brief' | 'proactive' | 'roundup'), `channel_id` TEXT,
    `model` TEXT, `input_tokens`, `output_tokens` BIGINT, `cost_usd` NUMERIC(12,6), `created_at` TIMESTAMPTZ. The
    background cap sums this table for the month; the answering cap keeps summing `turn.cost_usd`.
- **V12__proactive.sql (Phase 9)**
  - `tracked_item`: `id` BIGSERIAL, `kind` TEXT ('linear' | 'trello' | 'sales0' | 'gdoc' | 'ask' | 'review'), `ref`
    TEXT (URL or identifier), `channel_id`, `thread_ts` TEXT (the original thread), `owner_slack_id` TEXT, `due` DATE,
    `state` JSONB (last snapshot), `first_seen`, `last_checked`, `last_nudged_at` TIMESTAMPTZ, `nudges` INT DEFAULT 0,
    `closed` BOOLEAN DEFAULT false; UNIQUE (`kind`, `ref`, `channel_id`).
  - `channel_roundup`: `channel_id` TEXT PK, `last_posted_at` TIMESTAMPTZ.
  - **Decided:** `tracked_scan`: scan progress per channel (how far stored messages have been scanned for items).
  - **Decided:** `nudge_post`: one row per nudge and roundup posted; the channels page reads it.

### Endpoints and settings

- `GET/POST /admin/t/<tenant>/channels` (Phase 6): owners and admins of the tenant; lists `channel_setting` rows
  whose `team_id` maps to the tenant (`Directory.workspaceTenant`); POST changes `mode` (CSRF, audit log line). Linked
  from `/admin/t/<tenant>`. From Phase 8 shows each channel's brief and the background spend; from Phase 9 the nudges
  sent in the last 30 days.
- `GET/POST /admin/models` (Phase 7): Zer0 operators only (ZER0_OPERATORS, or the bootstrap owner who owns the default
  tenant). Models offered: `claude-haiku-5-5`, `claude-sonnet-5-5`, `claude-opus-5-5`; anything else is refused.
  **Decided:** prices must be > 0; zero or negative is refused.
- `POST /internal/tick` (Phase 8): `Authorization: Bearer <ZER0_TICK_TOKEN>` (constant-time compare; empty setting =
  404; wrong bearer = 401). Runs due work in order: retention purge, brief refreshes, (Phase 9) item checks, urgent
  nudges, roundups. Each step checks the background budget first. Answers 200 with counts. **Decided:** item scanning
  runs every tick; checks, urgent nudges and roundups only Mon-Fri 09:30-19:00 Asia/Kolkata (constants). **Decided:** one tick at a
  time; a tick that arrives while one runs answers `{"skipped":"busy"}`.
- **Decided:** `deploy/deploy.sh` step `tick` (in the default steps) creates or updates the Cloud Scheduler job
  `zer0-tick` (`*/15 * * * *`, UTC, `POST <url>/internal/tick` with the bearer). It is skipped when secret
  `zer0-tick-token` has no value.
  > **Assumed:** the project has the Cloud Scheduler API enabled and the deployer has scheduler rights.
- New settings: `ZER0_MESSAGE_RETENTION_DAYS` (0 = forever), `ZER0_BACKGROUND_BUDGET_USD` (50), `ZER0_TICK_TOKEN`
  (Phase 8); `ZER0_NO_CONFIRM_TOOLS` (Phase 7, comma-separated `agent__tool` names; default in spec/agent.md).
- **Decided:** `ZER0_BACKGROUND_BUDGET_USD=0` turns background work off. This differs from
  `ZER0_MONTHLY_BUDGET_USD=0`, which means no cap.
- **Decided:** `drive_*` tools can never be on `ZER0_NO_CONFIRM_TOOLS`; the code drops them from the list. They always
  need Confirm.

### Slack calls added

`reactions.add` (Phase 6, scope `reactions:write`; `already_reacted` ignored), `conversations.replies` (Phase 6,
newest 8 messages of a thread, `channels:history` / `groups:history`), `conversations.info` channel name (Phase 6),
`conversations.history` (Phase 8 backfill). Events added to `slack/manifest.yml`: `member_joined_channel` (Phase 6),
`reaction_added`, `reaction_removed` (Phase 8). Slack sends a message that mentions Zer0 twice (`app_mention` and
`message`); the `message` copy is skipped for answering (as today) and, from Phase 8, is the one that is stored.

## Conventions

- Config only from the environment (`ZER0_*`), documented in `.env.example`. Secrets and tokens never logged; logs
  name people by Zer0 user id.
- Every Slack call failure degrades to "shared knowledge only" for the audience, never to more access.
- Tests: JUnit 5, real Postgres test database (`zer0_test`), fake Slack, fake MCP and fake Google servers over local
  HTTP.
