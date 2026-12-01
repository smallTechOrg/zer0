# Architecture

## Stack

Java 25, Spring Boot 4.1 (web MVC, JDBC, Flyway), PostgreSQL. Same stack as tools0 (binding choice by the user,
2026-12-01), so code and operations are shared. No Slack SDK: Zer0 calls the few Slack Web API methods it needs
with the JDK HTTP client and Gson. LLM: Anthropic Java SDK (default) or any OpenAI-compatible endpoint
(e.g. router0), both behind one `LlmClient` interface copied from tools0.

## Layout

```
src/main/java/com/zer0/
  Zer0Application.java
  config/       Zer0Properties (all ZER0_* settings), DatabaseBootstrap (create the DB on first boot)
  slack/        SlackSignature, SlackApi (Web API over HTTP), SlackEventsController (/slack/events,
                /slack/interactions, hold-open), AudienceBuilder, ReplyRenderer, SlackHandler
  mcp/          McpClient (Streamable HTTP, JSON responses), AgentRegistry (configured MCP servers)
  agent/        LlmClient + Anthropic/OpenAI-compatible clients, Zer0Agent (tool loop), SystemPrompt
  log/          ConversationLog (threads, turns and ratings in Postgres; the queries behind /admin), Budget
  web/          HealthController, AdminController (/admin/turns, /admin/feedback/summary)
src/main/resources/db/migration/   Flyway V1..
```

## Request flow

1. Slack POSTs an event. The signature is checked on the raw bytes (5-minute window). URL verification is
   answered. A known event id is answered 200 at once.
2. On Cloud Run (request-based CPU) the request is **held open** until the reply is posted (up to
   `ZER0_SLACK_HOLD_OPEN_SECONDS`, default 280); Slack's retries of an event already in flight are dropped.
3. `SlackHandler` posts a status message in the thread, builds the audience, loads the thread's history and runs
   `Zer0Agent`.
4. `Zer0Agent` offers the model the tools of every configured MCP server, minus the arguments Zer0 fills in
   itself (`audience`, `conversation`, `asker_slack_id`). It calls tools until the model writes its reply (max
   `ZER0_AGENT_MAX_STEPS`).
5. The status message is replaced by the reply, sources and feedback buttons; the turn is logged.

## Admin endpoints (read-only)

The database is on a private network, so the owner reads recent turns and ratings over HTTP. Both need
`Authorization: Bearer <ZER0_ADMIN_TOKEN>`, compared in constant time; when the setting is unset or empty they are
disabled and answer 401 to everyone. Nothing is written, and the token is never logged.

- `GET /admin/turns?limit=50&rating=up|down|none&since=<ISO date or date-time>`: newest first (limit 1..200). Each
  turn: `id`, `time`, `askerSlackId`, `channelKind` (`dm` / `private` / `public` / `unknown`), `question`, `reply`
  (cut at 4000 characters, then `replyTruncated`), `outcome`, `tools` (`agent`, `name`, `error`, `durationMs`, from
  `turn.tool_calls`), `inputTokens`, `outputTokens`, `costUsd`, `agentCostUsd`, `durationMs`, `error`, `ratings`
  (`userId`, `rating`, `time`).
- `GET /admin/feedback/summary`: `last7Days` and `last30Days` (by the time of the rating), each with `up`, `down`
  and `byAgent` (every agent called in the rated turn; `(no agent)` when none was).

## Conventions

- Config only from the environment (`ZER0_*`), documented in `.env.example`. Secrets never logged.
- Every Slack call failure degrades to "shared knowledge only" for the audience, never to more access.
- Tests: JUnit 5, real Postgres test database (`zer0_test`), fake Slack and fake MCP servers over local HTTP.
