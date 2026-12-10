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

## SMA-191: Zer0 in Slack as a well-mannered, useful teammate (Phases 6–9)

Behaviour: spec/slack-teammate.md. Design: spec/architecture.md › "Slack teammate (SMA-191)", spec/agent.md ›
"Slack teammate (SMA-191)". Java paths are under `src/main/java/com/zer0/`, test paths under
`src/test/java/com/zer0/`, migrations under `src/main/resources/db/migration/`. Slack reaches only
https://zer0.smalltech.in: every user test runs after the root session deploys the phase. Live checks read
`ZER0_LLM_BASE_URL` / `ZER0_LLM_MODEL` / `ZER0_LLM_API_KEY` from `.env` (router0), run only with `ZER0_LIVE=1`, and
set them on the app with `@DynamicPropertySource` (the test profile blanks the model). They use the real Postgres test
database `zer0_test`, `FakeSlackServer` and `FakeMcpServer`.

## Phase 6: channel manners

**Goal:** in channels Zer0 speaks only when addressed, reacts 👀 when tagged in passing, answers in a few lines with
a live progress line, can be quieted per thread or channel (and switched by an admin per channel), and introduces
itself in one line when added. Fixes the Dec 2 "Thanks Sai" case.

Slices (disjoint; all can start at once because the contracts below are pinned):

| Slice | Owns | Depends on |
|---|---|---|
| `addressing` | `slack/Addressing.java` (the rules, pure code), `agent/AddressClassifier.java` (`classify_message`), tests `slack/AddressingTest.java`, `agent/AddressClassifierTest.java` | — |
| `slack-api` | `slack/SlackApi.java` (`addReaction`, `threadReplies`, `channelName`), `slack/manifest.yml` (scope `reactions:write`, event `member_joined_channel`), `support/FakeSlackServer.java` (records `reactions.add`; `conversations.replies` from a `threads` map that `chat.postMessage` / `chat.update` keep current; `conversations.info` with `name`; `users.info` names from a `names` map), test `slack/SlackApiEncodingTest.java` | — |
| `channel-settings` | `V8__channel_manners.sql`, `slack/ChannelSettings.java`, `web/ChannelsPageController.java` (`/admin/t/<tenant>/channels`), the one link line to it in `web/AdminPagesController.java`, test `web/ChannelsPageTest.java` | — |
| `voice` | `agent/SystemPrompt.java` (length discipline, one-line status answers, thread awareness), `agent/Zer0Agent.java` (status text per tool: verb, agent, "(step n)"), test `agent/Zer0AgentTest.java` | — |
| `handler` | `slack/SlackHandler.java` (addressing step, 👀, quiet commands and acks, Off note, `member_joined_channel` intro, decision turns, progress at most 1/s with held-back text shown next), `log/ConversationLog.java` (`insertDecision`, `lastReplyAsker`), tests `SlackFlowTest.java` (scripted `oneShot` answers by tool name: `classify_message` / `classify_reply`), `SlackIdentityTest.java` (only if a rule change breaks it) | contracts of `addressing`, `slack-api`, `channel-settings` |
| `scenarios` | `support/MannersScenarios.java` (the cases below as data), `ChannelMannersTest.java` (scripted model), `live/LiveChannelMannersCheck.java` (real model) | contracts of `slack-api`, `channel-settings`; green only with `handler` |
| `docs` | `README.md` (manners, quiet, channels page, the live check command, the manual Slack steps incl. the docs0 → zer0 rename) | — |

Contracts (pinned):

```java
// slack/Addressing.java — no I/O
public enum Action { REPLY, SILENT, EYES, QUIET, UNQUIET, OFF, HINT, JUDGE }
public record Input(String eventType /* app_mention | message */, boolean dm, String botUserId, String rawText,
        boolean inThread, boolean zer0Thread /* Zer0 has posted in it */,
        boolean followsZer0ReplyToSender /* previous thread message is Zer0's reply to this sender */,
        String channelMode /* on | quiet | off */, boolean threadQuiet) {}
public record Decision(Action action, boolean channelScope /* QUIET/UNQUIET: channel, else thread */,
        boolean mentioned, String rule /* "r1".."r11", for logs */) {}
public static Decision decide(Input in);

// agent/AddressClassifier.java — never throws; on failure action = mentioned ? "eyes" : "silent", tokens 0
public record Verdict(String action /* reply | silent | eyes */, String reason, long inputTokens, long outputTokens) {}
public Verdict judge(List<String> threadLines /* "Name: text", oldest first, ≤ 8 */, String authorName,
        String message, boolean mentioned);

// slack/SlackApi.java
public record Message(String ts, String user, String botId, String text) {}
public List<Message> threadReplies(String channel, String threadTs, int newest); // oldest first, parent included
public void addReaction(String channel, String ts, String name);                  // already_reacted ignored
public String channelName(String channel);                                        // null when unknown

// slack/ChannelSettings.java
public String mode(String channelId);                                  // "on" when there is no row
public void touch(String channelId, String teamId, String name);       // creates the row if missing
public void setMode(String channelId, String mode, String setBy);
public boolean threadQuiet(String channelId, String threadTs);
public void setThreadQuiet(String channelId, String threadTs, boolean quiet, String setBy);
public boolean markIntroduced(String channelId, String teamId);        // true only the first time
public record Channel(String id, String name, String mode, String setBy, java.time.OffsetDateTime setAt) {}
public List<Channel> channels(String teamId);

// log/ConversationLog.java
public long insertDecision(long conversationId, String slackUserId, String text, String outcome /* SILENT|EYES|QUIET|OFF */,
        long inputTokens, long outputTokens, java.math.BigDecimal costUsd);
public Optional<String> lastReplyAsker(String channelId, String threadTs); // asker of the newest REPLIED turn
```

`followsZer0ReplyToSender` is true when the newest earlier message from `threadReplies` is Zer0's (user = bot user id)
and `lastReplyAsker` is the sender; when `threadReplies` fails it falls back to `lastReplyAsker` alone.

Scenarios (`support/MannersScenarios.java`; users USAI "Sai", UVAR "Vartika", bot UZER0; Zer0's earlier reply is
seeded as a `conversation` + `REPLIED` turn and as messages in `FakeSlackServer.threads`):

| # | Thread before | Event under test | Expected | Model judge |
|---|---|---|---|---|
| S1 | Sai: "@Zer0 what's the refund window for monthly customers?" · Zer0: "Monthly customers have 21 days." · Sai: "Vartika, I've updated the client proposal with that." | Vartika: "Thanks Sai" | silent, turn `SILENT` | yes |
| S2 | Vartika: "@Zer0 find the latest homepage design doc" · Zer0: "Here it is: Homepage v3." · Sai: "Also look at the pricing page mock, Vartika" | Vartika: "This too. Not bad I would say" | silent | yes |
| S3 | as S1 | Sai: "FYI <@UVAR>" | silent | no |
| S4 | as S1 | Sai: "FYI <@UZER0>" (`app_mention`) | 👀 only | no |
| S5 | as S1 | Vartika: "<@UVAR> the numbers are in the sheet <@UZER0>" (`app_mention`) | 👀 only | yes |
| S6 | — | Sai: "<@UZER0> how long do monthly customers have for a refund?" | reply ≤ 3 lines, ≤ 400 chars | no |
| S7 | as S1 without Sai's last line | Sai: "and for annual plans?" | reply | no |
| S8 | as S7 | Sai: "what about annual plans then" | reply | yes |
| S9 | as S7 | Sai: "Zer0, quiet here" then Sai: "what about annual plans then" then Sai: "<@UZER0> what about annual plans?" | one-line ack; silent (judge not called); reply | no |
| S10 | DM | "are you working?" | reply ≤ 2 lines, ≤ 200 chars | no |
| S11 | — | "<@UZER0> are you connected?" | reply ≤ 2 lines, ≤ 200 chars | no |
| S12 | — | `member_joined_channel` for UZER0, twice | one intro line, then nothing | no |
| S13 | channel set Off on the page | "<@UZER0> refund window?" | no post, one ephemeral note | no |

`ChannelMannersTest` runs S1–S13 with a scripted model (judge verdicts scripted per scenario; asserts the judge was
called exactly where the table says "yes"). `LiveChannelMannersCheck` runs S1, S2, S5, S6, S7, S8, S9, S10, S11 with
the real model, sets `zer0.slack.hold-open-seconds` to 150 so each event finishes before the assertions, prints each
decision and reply, and asserts reply / silent / 👀 from `FakeSlackServer` calls (`chat.postMessage` in the thread,
`reactions.add` with `eyes`, nothing) and the length limits.

Model: the live check runs with the default model from `.env` (`ZER0_LLM_MODEL=claude-haiku-5-5`, verified through
router0); Phases 7–9 rerun it with the same default. The user changed the default from Sonnet to Haiku mid-build
(2026-12-10); see spec/agent.md › "Model".

> **Assumed:** each live scenario runs once per gate. If a judged scenario proves flaky, the fix is the judge's prompt,
> not a retry in the test.

**Gate:**

```
./mvnw -B verify \
  && test -f target/surefire-reports/TEST-com.zer0.ChannelMannersTest.xml \
  && test -f target/surefire-reports/TEST-com.zer0.slack.AddressingTest.xml \
  && set -a && . ./.env && set +a \
  && ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveChannelMannersCheck \
  && ! grep -q '<skipped' target/surefire-reports/TEST-com.zer0.live.LiveChannelMannersCheck.xml
```

Then the boot check: `./mvnw spring-boot:run`, and in a second shell `curl -sf localhost:8090/health` answers 200
(Database, Model, Slack and each MCP server listed).

**Manual steps before the user test (user, in Slack):** paste the updated `slack/manifest.yml` (adds `reactions:write`
and `member_joined_channel`) → Save → Reinstall to Workspace; rename the bot username docs0 → zer0 (App Home → Edit);
on `/admin/t/smalltech` link all Slack members and give everyone roles on the agents.

**User test (after the root session deploys):** `/invite @Zer0` in a test channel → one intro line. "@Zer0 what's our
refund window?" → a 1–3 line answer in the thread, the status line showing "Asking tools0…" first. In that thread a
teammate writes to you "Thanks <your name>" → Zer0 stays silent; "FYI @Zer0" → only 👀. "Zer0, quiet here" → one-line
ack; then "what about annual plans then" → silent; "@Zer0 what about annual plans?" → answer. DM "are you working?"
→ one line. `/admin/t/smalltech/channels` → set the channel Off → "@Zer0 hi" gets only a private note. `/admin/turns`
shows the `SILENT` / `EYES` / `QUIET` decisions. Not yet: actions without Confirm, channel memory, proactive input.

## Phase 7: actions

**Goal:** Zer0 opens Google links directly, comments on and creates Google Docs, makes small writes without Confirm,
asks for one Confirm per batch that any teammate can press with results on the same message, and runs on a model
chosen at runtime (default claude-haiku-5-5).

| Slice | Owns | Depends on |
|---|---|---|
| `models` | `agent/LlmClient.java` (`LlmTurn` gains `BigDecimal costUsd` with a 6-argument constructor keeping `null`; `LlmSession.useModel(String)` default no-op), `agent/RoutingLlmClient.java`, `agent/ModelSettings.java`, `agent/ModelConfig.java`, `agent/OpenAiCompatibleLlmClient.java` and `agent/AnthropicLlmClient.java` (model per session, switchable), `web/ModelsPageController.java` (`/admin/models`), `V10__model_settings.sql`, tests `agent/RoutingLlmClientTest.java`, `web/ModelsPageTest.java` | — |
| `agent-loop` | `agent/Zer0Agent.java` (small writes from `ZER0_NO_CONFIRM_TOOLS` run directly, ≤ 5 per answer; `Reply` gains `List<Done> done`, `record Done(String server, String tool, String url, String label, String error)`; cost from `LlmTurn.costUsd()` when set), `agent/ProposalSummary.java` (labels for the new tools), `config/Zer0Properties.java`, `src/main/resources/application.yml`, `.env.example` (`ZER0_NO_CONFIRM_TOOLS`), test `agent/Zer0AgentTest.java` | `models` (`LlmTurn.costUsd()` contract) |
| `batch-confirm` | `slack/SlackHandler.java` (one batch per turn; any teammate with editor on every agent in it; runs as the presser; "Copying n/m…" on the card; ✅/❌ lines on the same message; "Done:" lines from `Reply.done`), `slack/ReplyRenderer.java` ("Confirm all (n)" / "Cancel", value = turn id; result and Done lines), `log/PendingCallLog.java` (`claimBatch(turnId, user)`, `decided_by`, `position`), `V9__batch_confirm.sql`, tests `SlackFlowTest.java`, `slack/ReplyRendererTest.java` | `agent-loop` (`Reply.done` contract) |
| `prompt` | `agent/SystemPrompt.java` (Google links → `tools0__open_google_file`, or when it is not offered one line "I can't open links directly yet" then `search_docs` / `ask_docs` by title; new doc → `drive_create_file` kind doc; copy → `drive_copy_file` with `file_id` from the link's `/d/<id>/` segment or `id=` parameter; small writes are done at once, say "Done"; ask one short question with options when unclear; never guess a write's target) | — |
| `live` | `live/LiveActionsCheck.java` (real model, default model claude-haiku-5-5: a Docs link → `open_google_file` with that URL; the same question with `open_google_file` not offered → the "can't open links directly yet" line and a `search_docs` or `ask_docs` call, no error; "comment on <doc> ..." → `comment_google_doc` with no Confirm; "add a Linear issue ..." → `linear_create_issue` with no Confirm; "copy these 8 files to <folder>" → one batch of 8 `drive_copy_file` proposals, each `file_id` taken from its link), `support/FakeMcpServer.java` (tools0's existing tools used here plus the missing ones below, with their annotations; a switch to leave out `open_google_file`) | contracts |
| `docs` | `README.md` (small writes, batch Confirm, `/admin/models`, `ZER0_NO_CONFIRM_TOOLS`) | — |

**Already in tools0 (used as they are; contracts in tools0's spec/mcp.md › Tools):** `linear_list_teams`,
`linear_create_issue`, `trello_list_boards`, `trello_create_card`, `drive_create_file` (create a doc: `kind` doc),
`drive_copy_file`, `drive_move_file`, `search_docs`, `read_document`, `ask_docs`. Drive takes ids, not URLs: the model
takes `file_id` from the `/d/<id>/` segment or the `id=` parameter of a Docs / Drive link.

**Cross-repo dependencies (tools0, still missing; the root session decides how):** each tool takes the injected `asker_slack_id`
and acts as the person in `X-Zer0-Identity` (`email`) through Google domain-wide delegation, so a person reaches only
what their own Google account can. Errors are `isError: true` with `structuredContent.error`.

| Tool | Arguments | Result (`structuredContent`) | readOnlyHint |
|---|---|---|---|
| `open_google_file` | `url` string (Docs / Sheets / Slides / Drive file URL), `max_chars` int (optional, default 40000) | `title`, `url`, `mime_type`, `kind` (doc, sheet, slides, pdf, other), `modified_time`, `owner_email`, `text` (a sheet: each tab as "Tab: <name>" then rows), `truncated`; errors `no_access`, `not_found`, `unsupported`, `too_large` | true |
| `comment_google_doc` | `url` string, `text` string (≤ 2000), `quote` string (optional: text in the doc to anchor to) | `url` (link to the comment), `comment_id`, `title` | false |
| `linear_update_issue` | `issue` string (e.g. "SMA-12"), optional `state`, `assignee_email`, `priority` (0–4), `labels_add` [string], `due_date` (YYYY-MM-DD) | `identifier`, `url`, `title` | false |
| `linear_comment` | `issue` string, `body` string | `identifier`, `url` | false |
| `trello_update_card` | `card` string (URL or id), optional `list`, `members_add` [email], `due` (ISO date), `labels_add` [string] | `title`, `url` | false |
| `trello_comment` | `card` string, `text` string | `title`, `url` | false |

**Graceful degradation (Decided):** Phase 7 ships before tools0 adds these. A missing tool is simply absent from
Zer0's tool list. Without `open_google_file`, Zer0 says plainly it cannot open links directly yet and falls back to
`search_docs` / `ask_docs` by title; nothing breaks. Zer0's gate uses `FakeMcpServer`, so it does not wait for tools0.

**Gate:**

```
./mvnw -B verify \
  && test -f target/surefire-reports/TEST-com.zer0.agent.RoutingLlmClientTest.xml \
  && test -f target/surefire-reports/TEST-com.zer0.web.ModelsPageTest.xml \
  && set -a && . ./.env && set +a \
  && ZER0_LIVE=1 ZER0_LLM_MODEL=claude-haiku-5-5 ./mvnw -B test -Dtest='LiveChannelMannersCheck,LiveActionsCheck' \
  && ! grep -q '<skipped' target/surefire-reports/TEST-com.zer0.live.LiveActionsCheck.xml
```

Then the boot check as in Phase 6.

**User test (after deploy):** works now with tools0's existing tools: "@Zer0 add a Trello card 'Call Acme' to Sales"
→ done at once with a link, no Confirm. "@Zer0 create a doc 'Acme notes'" → one Confirm card → a Docs link. "@Zer0 copy
these 3 files to <folder>" (Drive links) → one "Confirm all (3)" card; a teammate presses it → "Copying 2/3…" then
three ✅ lines on the same card. "@Zer0 what does this say about pricing? <Google Doc link>" → until tools0 ships
`open_google_file`, one line saying it cannot open links directly yet, then an answer found by title; after, an
answer from that doc. After tools0 ships `comment_google_doc`: "@Zer0 comment on <doc> that the Q3 numbers are out of
date" → "Done:" with a link to the comment, no Confirm. `/admin/models` → switch the default to claude-sonnet-5-5 → the next answer's
turn in `/admin/turns` shows the new model's cost.

## Phase 8: channel memory

**Goal:** Zer0 remembers each channel as one ongoing conversation (stored messages, a living brief, learned answer
style) and remembers DMs, within a separate background budget.

| Slice | Owns | Depends on |
|---|---|---|
| `store` | `V11__channel_memory.sql`, `memory/ChannelMessages.java` (store, edit, delete, recent thread lines, purge older than retention), `memory/NoiseFilter.java`, test `memory/ChannelMessagesTest.java` | — |
| `slack-read` | `slack/SlackApi.java` (`channelHistory(channel, oldestTs)`), `memory/Backfill.java` (last 30 days on join), `slack/manifest.yml` (events `reaction_added`, `reaction_removed`), `support/FakeSlackServer.java` (`conversations.history`), test `memory/BackfillTest.java` | `store` (`ChannelMessages.store` contract) |
| `briefs` | `memory/ChannelBriefs.java` (`write_brief`; channel and DM kinds), `memory/BackgroundBudget.java`, `web/TickController.java` (`POST /internal/tick`: purge, briefs), `config/Zer0Properties.java`, `src/main/resources/application.yml`, `.env.example` (`ZER0_MESSAGE_RETENTION_DAYS`, `ZER0_BACKGROUND_BUDGET_USD`, `ZER0_TICK_TOKEN`), tests `memory/ChannelBriefsTest.java`, `web/TickControllerTest.java` | `store` |
| `context` | `agent/Zer0Agent.java` (`answer(..., Memory memory, ...)` overload, `record Memory(String brief, List<String> threadLines)`, put before the earlier exchanges), `agent/SystemPrompt.java` (use the brief's answer style; open asks), test `agent/Zer0AgentTest.java` | — |
| `wiring` | `slack/SlackHandler.java` (store every message event incl. edits / deletes before addressing; join → backfill; reactions on Zer0's messages → `ChannelFeedback`; pass `Memory`), `memory/ChannelFeedback.java`, `log/ConversationLog.java` (DM turns older than the last 10 for the DM brief), test `ChannelMemoryTest.java` | contracts of `store`, `slack-read`, `briefs`, `context` |
| `admin` | `web/ChannelsPageController.java` (brief per channel, background spend this month), test `web/ChannelsPageTest.java` | `briefs` |
| `deploy` | `deploy/deploy.sh` (secret `zer0-tick-token` → `ZER0_TICK_TOKEN`; Cloud Scheduler job `zer0-tick`, every 15 minutes, `POST <url>/internal/tick` with the bearer) | — |
| `live` | `live/LiveChannelBriefCheck.java` (real model writes a brief from a 60-message fixture with 20 Trello notifications: purpose and an open ask present, no Trello noise in it, ≤ 1500 chars) | `briefs` |
| `docs` | `README.md` | — |

**Gate:**

```
./mvnw -B verify \
  && test -f target/surefire-reports/TEST-com.zer0.ChannelMemoryTest.xml \
  && set -a && . ./.env && set +a \
  && ZER0_LIVE=1 ZER0_LLM_MODEL=claude-haiku-5-5 ./mvnw -B test -Dtest='LiveChannelMannersCheck,LiveChannelBriefCheck' \
  && ! grep -q '<skipped' target/surefire-reports/TEST-com.zer0.live.LiveChannelBriefCheck.xml
```

Boot check: `ZER0_TICK_TOKEN=local-tick ./mvnw spring-boot:run`, then `curl -sf localhost:8090/health && curl -sf -X
POST -H 'Authorization: Bearer local-tick' localhost:8090/internal/tick`.

**Manual step:** paste the updated manifest (adds `reaction_added`, `reaction_removed`) → Save → Reinstall. The root
session creates the `zer0-tick-token` secret and runs the deploy that creates the scheduler job.

**User test:** after a day of normal talk in a channel, `/admin/t/smalltech/channels` shows its brief (purpose,
people, topics, open asks) without Trello noise. "@Zer0 what's still open here?" → the open asks with thread links.
React 👎 and reply "too long" to a Zer0 answer twice → after the next refresh answers there are shorter. DM Zer0 about
something from last week → it remembers. "@Zer0 weekly update" → an on-demand summary; nothing is posted unasked.

## Phase 9: proactive input and nudges

**Goal:** Zer0 adds concrete, unasked input in threads, nudges stale and overdue items in their original threads
(urgent now, the rest in a weekly roundup at a lull), and stays within the background budget.

| Slice | Owns | Depends on |
|---|---|---|
| `tracking` | `V12__proactive.sql`, `proactive/TrackedItems.java` (Linear / Trello / sales0 company / Google refs from stored messages and Zer0's action results; asks and review requests from briefs), test `proactive/TrackedItemsTest.java` | — |
| `nudges` | `proactive/Nudges.java` (stale and urgent rules, templates, once a week, twice at most; skips Linear / Trello checks when the tool is not offered), `proactive/Roundups.java` (weekly, lull, skip when empty), `web/TickController.java` (adds item checks, urgent nudges, roundups), tests `proactive/NudgesTest.java`, `proactive/RoundupsTest.java` | `tracking` (`TrackedItems` contract) |
| `proactive` | `proactive/ProactiveReplies.java` (prefilter, `consider_message`, restricted run, validation, limits), `agent/Zer0Agent.java` (`answerReadOnly`: read-only tools, max 3 steps), `agent/SystemPrompt.java` (the proactive variant), test `proactive/ProactiveRepliesTest.java` | — |
| `wiring` | `slack/SlackHandler.java` (a SILENT, stored message is offered to `ProactiveReplies`), `log/ConversationLog.java` (`PROACTIVE` and `NUDGE` turns, cost 0; spend in `background_spend`), test `ProactiveFlowTest.java` | `proactive` contract |
| `admin` | `web/ChannelsPageController.java` (nudges and unasked replies of the last 30 days per channel) | — |
| `live` | `live/LiveProactiveCheck.java` (a thread about "the login bug" with a matching Linear issue in the fake → one reply linking it; an opinion → nothing), `support/FakeMcpServer.java` (the read tools below, and a mode without `linear_get_issue` / `trello_get_card`) | contracts |
| `docs` | `README.md` | — |

**sales0 (already offered, no change needed):** `due_follow_ups` (`owner`, `from`, `to`, `limit`) lists overdue and
due-today follow-ups with company, assignee and due date. `company_details` (`company_id` or `name`) gives one
company's next and open follow-ups and its last touch. Zer0 uses these for sales0 items.

**Cross-repo dependencies (still missing in tools0; read-only, as the item's owner):**

| Agent / tool | Arguments | Result | readOnlyHint |
|---|---|---|---|
| tools0 `linear_get_issue` | `issue` string (identifier or URL) | `identifier`, `title`, `url`, `state`, `state_type` (backlog, unstarted, started, completed, canceled), `assignee_email`, `updated_at`, `due_date` | true |
| tools0 `trello_get_card` | `card` string (URL or id) | `title`, `url`, `list`, `closed`, `due`, `due_complete`, `member_emails`, `last_activity` | true |

**Decided (binding): graceful degradation.** When tools0 does not offer `linear_get_issue` or `trello_get_card`, Zer0
skips the staleness check for those items. No error, no guessing. It still tracks the references. It nudges only on
what it can verify: sales0 follow-ups, unanswered asks and unacknowledged review requests from thread history. The
gate and the live check use `FakeMcpServer` only, so they do not wait for tools0.

**Gate:**

```
./mvnw -B verify \
  && test -f target/surefire-reports/TEST-com.zer0.proactive.NudgesTest.xml \
  && grep -q 'testcase name="skipsLinearAndTrelloWhenToolsAbsent' target/surefire-reports/TEST-com.zer0.proactive.NudgesTest.xml \
  && test -f target/surefire-reports/TEST-com.zer0.ProactiveFlowTest.xml \
  && set -a && . ./.env && set +a \
  && ZER0_LIVE=1 ZER0_LLM_MODEL=claude-haiku-5-5 ./mvnw -B test -Dtest='LiveChannelMannersCheck,LiveProactiveCheck' \
  && ! grep -q '<skipped' target/surefire-reports/TEST-com.zer0.live.LiveProactiveCheck.xml
```

`NudgesTest.skipsLinearAndTrelloWhenToolsAbsent`: the fake offers no `linear_get_issue` / `trello_get_card` → the
references are still tracked, no Linear or Trello nudge, no error; an overdue sales0 follow-up and an unanswered ask
are still nudged. The other `NudgesTest` cases run with both tools offered by the fake.

Boot check as in Phase 8 (health and one tick).

**User test:** in a channel, a teammate writes "the login bug is back on mobile" while a Linear issue about it exists
→ one thread reply linking the issue. Someone writes "I think we should redesign the homepage" → nothing. A sales0
company mentioned in a thread has a follow-up due yesterday → at the next tick in working hours a nudge in that thread
mentioning the assignee. (A Trello card due yesterday gets the same nudge once tools0 offers `trello_get_card`; until
then, no Trello nudge.) "Zer0, quiet here" in a thread → no nudges there. After a week with stale items and a quiet afternoon → one
roundup; a week with nothing → none. `/admin/t/smalltech/channels` shows the nudges sent and the background spend.
