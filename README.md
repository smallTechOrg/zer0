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

In channels Zer0 speaks only when it is addressed (below). Behaviour: `spec/slack-teammate.md`.

## In Slack: channel manners

**DMs:** every message is for Zer0 and gets a reply.

**Channels and group DMs** (Zer0 joins only when invited with `/invite @Zer0`): the first rule that matches decides.

| The message | Zer0 |
|---|---|
| from a bot, from Zer0 itself, or a join / leave / edit | ignores it |
| in a channel an admin switched **Off** | stays silent; an @mention gets a private note "An admin has switched me off in this channel." |
| a quiet / unquiet command to Zer0 | applies it and acknowledges in one line |
| starts with @Zer0 | replies (a bare @Zer0: a one-line hint at top level, 👀 in a thread) |
| tags @Zer0 in passing: "FYI @Zer0", "cc @Zer0", "looping in @Zer0" | 👀 only, no text |
| tags @Zer0 elsewhere | one cheap model check decides: reply or 👀 |
| starts with Zer0's name: "Zer0, …", "hey zer0: …", "docs0 …" ("zero" only with "," or ":") | replies |
| tags someone else and not Zer0 ("FYI @Vartika") | silent |
| not in a thread Zer0 has posted in (every top-level message included) | silent |
| a question ("…?") right after Zer0's reply, from the person Zer0 answered | replies |
| in a quiet thread or channel | silent |
| anything else in a thread Zer0 has posted in | one cheap model check: reply only when it is addressed to Zer0 or continues that person's conversation with Zer0; thanks, opinions and talk between people stay silent |

The model check sees the thread's last 8 messages with their authors and costs about $0.001–0.003; its tokens count
towards `ZER0_MONTHLY_BUDGET_USD`. If it fails, Zer0 stays silent (👀 when it was tagged). Every decision on a message
that mentions Zer0 or is in a thread Zer0 has posted in is logged as a turn: `REPLIED`, `SILENT`, `EYES`, `QUIET` or
`OFF`, so `/admin/turns` shows why Zer0 spoke or did not.

**Answers are short:** 1–3 lines, or a lead line plus at most 5 bullets; more only when asked ("details", "full
list", "step by step"). "Are you working?" and other status questions get one line. While Zer0 works, the reply
starts as one status line that changes at each step ("Asking tools0…", "Searching inbox0… (step 3)"), at most once a
second, and the answer replaces it.

**Joining a channel:** Zer0 posts one line, once per channel ever: "Hi, I'm Zer0. Ask me by @mentioning me or
starting with “Zer0,”. Say “Zer0, quiet here” to keep me out of a thread." (not in a channel set Off).

### Quiet

Quiet means no unasked input: no judged replies, no unasked replies and no nudges. Zer0 still answers when asked (@mention at the start, its name at
the start, a question right after its reply to you).

- Quiet: "Zer0, quiet here", "be quiet", "stay quiet", "quiet in this thread", "quiet in this channel", "stop chiming
  in" (by @mention or name, any case).
- Back to normal: "Zer0, speak up here", "you can chime in", "unquiet".
- Said in a thread: that thread only, unless the text says "channel". Said at top level: the whole channel.
- Anyone in the channel may do it. Zer0 answers in one line ("OK, I'll stay quiet in this thread unless someone asks
  me directly."). In a DM nothing changes ("I only reply in DMs when you write to me.").

### Channels page

`/admin/t/<tenant>/channels` (e.g. https://zer0.smalltech.in/admin/t/smalltech/channels), for the tenant's owners
and admins, linked from `/admin/t/<tenant>`: every channel Zer0 is in or has heard from, with a switch **On / Quiet
/ Off** and who set it when. On: normal. Quiet: as above, for the whole channel. Off: Zer0 does not post there at all
(no intro either) and cannot be switched back from Slack. A change applies to the next message and is logged with
the admin's Zer0 user id.

## In Slack: actions

**Google links:** "@Zer0 what does this say about pricing? <Google Doc link>" opens the Doc, Sheet, Slides or Drive
file through tools0's `open_google_file`, with the asker's own Google access. Until tools0 offers that tool, Zer0 says
in one line that it cannot open links directly yet, then finds the file by title with `search_docs` / `ask_docs`;
nothing fails.

**Small writes run at once, without Confirm:** comments (Google Doc, Linear, Trello), a new Linear issue or Trello
card, assigning, labels, due dates, status or list moves. The reply ends with what was done and links, e.g. "Done:
<ENG-12>, commented on <Plan v2>". At most 5 per answer; the 6th and later join the Confirm batch below. Which tools
count as small writes is `ZER0_NO_CONFIRM_TOOLS` (qualified `agent__tool` names, comma separated; empty = every write
needs Confirm). Default: `tools0__linear_create_issue, tools0__trello_create_card, tools0__comment_google_doc,
tools0__linear_update_issue, tools0__linear_comment, tools0__trello_update_card, tools0__trello_comment`. A listed
tool that tools0 does not offer yet is simply absent.

**Bigger writes need one Confirm per batch:** creating or copying documents (`drive_create_file` with kind doc,
`drive_copy_file`), moving files and anything else not on the list. All proposals of one answer form one card,
"Confirm all (n)" / "Cancel". **Any teammate** with editor access to every agent in the batch may press it, not only
the asker; the calls run as the person who pressed, and the card says who did. The card shows "Copying 3/8…" while it
works, then one ✅ / ❌ line per item on the same message. For copies Zer0 takes the Drive id from each link (the part
after `/d/`, or the `id=` parameter). Requests expire after 1 hour.

**When it is unclear** which board, team or file is meant, Zer0 asks one short question with options ("Which board:
*Sales* or *Ops*?"). It never guesses the target of a write.

## In Slack: channel memory

Zer0 remembers each channel as one ongoing conversation, and each DM with it.

- **Stored messages:** every message of the channels and group DMs Zer0 is in is stored (table `slack_message`)
  before Zer0 decides whether it is addressed, whether or not it then says anything, in any mode (On, Quiet, Off).
  Edits are applied and deleted messages removed. Messages from bots and apps (Trello, Linear, GitHub notifications, Zer0
  itself) and Slack's system messages are stored but marked noise and never reach the model. Zer0's DMs are never
  stored there, and Zer0 never sees DMs between people. Storing never delays or blocks an answer: a failure is
  logged and the reply goes on.
- **On joining a channel** Zer0 posts its intro (not in an Off channel) and then reads back the last 30 days
  (top-level messages and the replies of up to 100 threads). The read-back runs while Slack's request is held open,
  because Cloud Run only gives CPU to open requests; the intro is posted first, so it never waits for it.
- **Retention:** `ZER0_MESSAGE_RETENTION_DAYS` (default 0 = keep forever). When above 0, older messages are deleted at
  the next tick.
- **Channel brief:** a short model-written summary per channel (at most ~1500 characters): purpose, people and their
  roles, up to 5 ongoing topics, open asks (who asked whom, what, when, with the thread), and how the channel likes
  answers. Refreshed at a tick once 30 new messages have arrived, or 24 h after the last refresh when there are new
  ones. Every answer in that channel gets the brief plus the thread's last 20 stored messages (noise left out); a
  channel's brief is never used in another channel. Admins read it on the channels page.
- **Learning answer style:** 👍/👎, any reaction on Zer0's messages (`reaction_added` / `reaction_removed`) and
  replies like "too long" in Zer0's threads feed "how the channel likes answers" at the next refresh. Example: react
  👎 and reply "too long" to an answer twice; after the next refresh answers there are shorter.
- **DMs:** the last 10 exchanges verbatim plus a DM brief that summarises older ones (refreshed after 10 more), so "the
  thing we talked about last week" works.
- **Updates on demand only:** "@Zer0 what's still open here?" lists the open asks from the brief with thread links;
  "@Zer0 weekly update" (or "daily update", "metrics for X") answers from channel memory and the agents. Zer0 never
  posts a scheduled report.
- **Background budget:** brief refreshes are background work with their own monthly cap,
  `ZER0_BACKGROUND_BUDGET_USD` (default **$50/month**; **0 = no background work**, so no briefs). When it is reached,
  refreshes stop until the next month (UTC); answers carry on under `ZER0_MONTHLY_BUDGET_USD`. The channels page shows
  this month's background spend.
- **The tick:** `POST /internal/tick` with `Authorization: Bearer $ZER0_TICK_TOKEN` runs the retention purge, then due
  brief refreshes (at most 5 channels and 5 DMs per tick), then the watched items, nudges and roundups (below). Cloud Scheduler job `zer0-tick` calls it every 15 minutes.
  `ZER0_TICK_TOKEN` empty = the endpoint answers 404 (no purge, no briefs). Locally:

  ```bash
  ZER0_TICK_TOKEN=local-tick ./mvnw spring-boot:run
  curl -sf localhost:8090/health && curl -sf -X POST -H 'Authorization: Bearer local-tick' localhost:8090/internal/tick
  ```

## In Slack: proactive input and nudges

Zer0 adds **concrete, unasked input** in threads and **nudges stale and overdue items** in the thread they came from.
Quiet means none of this: no unasked replies and no nudges in a quiet thread or a Quiet channel, nothing at all in an
Off channel. Zer0 still answers when asked.

**Unasked replies** (`ProactiveReplies`). A person's channel message that Zer0 stays silent on (not addressed to it,
stored in channel memory, not from a bot or app) may get one short thread reply when Zer0 can add something concrete:
an existing doc, issue or card, a duplicate, a missed date or a number. Example: "the login bug is back on mobile"
while a Linear issue about it exists → one thread reply linking the issue. Never opinions, summaries or recaps: "I
think we should redesign the homepage" → nothing. The steps, cheapest first:

1. A code prefilter: a link, a tracker id (ENG-12, #123), or a message of 6+ words with a number, a date or a word
   naming a concrete thing (bug, issue, card, doc, proposal, invoice, deadline, due, pricing, customer, a weekday,
   ...). Not a DM, not addressed to Zer0, channel On, thread not quiet, within the limits, background budget left,
   and the author is **linked** to a Zer0 account (Zer0 reads as that person, with their roles; an unlinked author
   gets nothing).
2. One cheap `consider_message` model check: look something up, or nothing (the default when unsure).
3. A read-only run (only tools marked read-only, at most 3 steps) as the author. The reply is kept only when it is at
   most 2 lines and **every link in it came from a tool result** of that run; otherwise nothing is posted.

Limits: at most **1 unasked reply per thread**, **3 per channel per day** (UTC), and none within **2 h** of the
previous one in that channel. Always a thread reply (a top-level message gets it in its own thread), never top level.
The check runs only after Zer0 decided to stay silent, on that message's own worker, so it never delays or changes an
addressed reply; any failure just means no reply. Each reply is logged as a `PROACTIVE` turn on `/admin/turns`
(cost 0 there: the model spend is background spend). Both model calls use the current default model from
`/admin/models`.

**Watched items** (`TrackedItems`): Linear issues, Trello cards, sales0 companies and Google Docs/Sheets that appear in
a channel thread, the ones Zer0 creates there (a small write's or a confirmed action's link, owned by the asker), and
open asks and review requests from the channel brief. Each is watched in the thread where it first appeared.

**Nudges** (`Nudges`, no model): at each tick in **working hours (Mon–Fri 09:30–19:00 Asia/Kolkata)**:

- **Stale:** a Linear issue not done with no update for 7 days; a Trello card not in a done list with no activity for
  7 days; an ask or review request with no reply or reaction from the person asked for 2 working days.
- **Urgent:** a due date today or past and not done (for a sales0 company: an overdue or due-today follow-up). Posted
  at the next tick in working hours as a reply in the original thread, mentioning the assignee or owner, e.g. "<@Sai>
  SMA-12 “Fix login” has had no update for 9 days (In Progress). Still on?"
- An item is nudged **at most once a week and twice in total**. Facts are read as the item's owner (their own
  identity); an owner who is not linked, or has no role on that agent, is skipped.

**Roundups** (`Roundups`, no model): everything stale but not urgent waits for the channel's weekly roundup, the one
top-level message Zer0 posts unasked: at most once every 6 days, only at a lull (no message from a person in the
channel for 2 h, in working hours), listing at most 8 items, each with a link to its thread. A week with nothing worth
listing gets no roundup.

**Background budget:** the proactive checks are background work under `ZER0_BACKGROUND_BUDGET_USD` (with the briefs,
default $50/month, recorded per call in `background_spend`); when it is reached, unasked replies, checks, nudges and
roundups stop until the next month (UTC) and answers carry on. **0 turns all background work off**, nudges included.
The channels page shows, per channel, the nudges, roundups and unasked replies of the last 30 days, and this month's
background spend.

**Agents used (read-only, as the item's owner):**

| Agent / tool | Used for |
|---|---|
| sales0 `due_follow_ups` (`owner`, `from`, `to`, `limit`) | overdue and due-today follow-ups of watched companies |
| sales0 `company_details` (`company_id` or `name`) | a watched company's next and open follow-ups, last touch |
| tools0 `linear_get_issue` (`issue`) | state, assignee, last update and due date of a watched Linear issue |
| tools0 `trello_get_card` (`card`) | list, members, last activity and due date of a watched Trello card |
| tools0 `search_docs`, `ask_docs`, `read_document` | the unasked replies' look-up |

**Still missing in tools0: `linear_get_issue` and `trello_get_card`** (contracts in `spec/roadmap.md` › Phase 9 ›
Cross-repo dependencies). Until tools0 offers them Zer0 **skips the staleness check** for Linear and Trello items: no
error, no guessing, no Linear or Trello nudge. It still tracks those references and nudges on what it can verify:
sales0 follow-ups, unanswered asks and unacknowledged review requests. Once tools0 ships them, the next tick checks
those items with no change in Zer0.

### Model (`/admin/models`)

The model is chosen at runtime, not at deploy: https://zer0.smalltech.in/admin/models (Zer0 operators
only; every change is logged with who made it). The default model, **claude-haiku-5-5**, does everything (answers, the addressing check, correction
checks, briefs, the unasked-reply checks). Optional **reasoning model** for multi-step work: after 2 tool rounds (editable) the rest of that answer
switches to claude-sonnet-5-5 (the default), Opus, or none. The page also holds the price per million tokens of each
model, so `/admin/turns` shows each turn's cost from the model that produced it. Only Anthropic models through router0.
`ZER0_LLM_MODEL` only sets the starting default; a change on the page applies to the next answer without a restart
or redeploy.

### What Zer0 needs from tools0

Used as they are today: `ask_docs`, `search_docs`, `read_document`, `linear_list_teams`, `linear_create_issue`,
`trello_list_boards`, `trello_create_card`, `drive_create_file`, `drive_copy_file`, `drive_move_file`.

Still missing in tools0 (contracts in `spec/roadmap.md` › Phase 7 › Cross-repo dependencies); each acts as the person
in `X-Zer0-Identity`, and until it ships it is simply not offered:

| Tool | Unlocks |
|---|---|
| `open_google_file` (read-only) | answering from a pasted Docs / Sheets / Slides / Drive link |
| `comment_google_doc` | "comment on <doc> that …" without Confirm |
| `linear_update_issue`, `linear_comment` | assign, label, due date, status, comments on Linear issues |
| `trello_update_card`, `trello_comment` | move, members, due date, labels, comments on Trello cards |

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
set -a; . ./.env; set +a; ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveChannelMannersCheck   # channel manners, real model
set -a; . ./.env; set +a; ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveActionsCheck          # actions, real model
set -a; . ./.env; set +a; ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveChannelBriefCheck     # channel brief, real model
set -a; . ./.env; set +a; ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveProactiveCheck        # unasked replies, real model
```

`ProactiveFlowTest` (part of `verify`) sends signed Slack events through the app with a scripted model behind the
runtime model router: "the login bug is back on mobile" in a thread, with the matching Linear issue in the fake tools0,
gets exactly one thread reply with the link and a `PROACTIVE` turn; an opinion, a quiet thread, a Quiet or Off channel,
an unlinked author, an addressed message (answered normally instead) and a second candidate in the same thread get
nothing unasked; a small write's Linear link is watched in its thread. `NudgesTest` and `RoundupsTest` cover the
nudge rules, working hours and the graceful skip when tools0 does not offer `linear_get_issue` / `trello_get_card`.
`LiveProactiveCheck` plays the login-bug thread and two opinions against the real model through router0 (default
`claude-haiku-5-5`): one reply linking the issue, and nothing for the opinions. Skipped without `ZER0_LIVE=1`.

`ChannelMemoryTest` (part of `verify`) sends signed Slack events through the app: messages, edits and deletes are
stored, Trello notifications are stored as noise and kept out of the model's context, a DM is answered with the DM
brief but not stored, Zer0's join reads the channel back, a reaction on Zer0's reply is recorded, the brief and the
thread's messages reach the model, and a failing store does not stop the reply. `LiveChannelBriefCheck` has the real
model write a brief from a 60-message fixture with 20 Trello notifications (purpose and an open ask present, no
Trello noise, at most 1500 characters); skipped without `ZER0_LIVE=1`.

`ChannelMannersTest` (part of `verify`) plays the channel-manners scenarios S1–S13 of `spec/roadmap.md` (Phase 6)
with a scripted model and checks that the model check runs exactly where the table says. `LiveChannelMannersCheck`
plays S1, S2, S5–S11 against the real model through router0 (`ZER0_LLM_BASE_URL`, `ZER0_LLM_MODEL`,
`ZER0_LLM_API_KEY` from `.env`; default model `claude-haiku-5-5`), with a fake Slack and a fake tools0, prints each
decision and reply, and checks reply / silent / 👀 and the length limits. It costs a few cents and is skipped
without `ZER0_LIVE=1`.

`LiveActionsCheck` sends Phase 7 requests through the app with the real model (default `claude-haiku-5-5`) and a fake
tools0 that offers the missing tools too: a Docs link is opened with `open_google_file`; with that tool left out Zer0
says it cannot open links directly yet and answers via `search_docs` / `ask_docs`; "comment on <doc> …" and "add a
Linear issue …" run at once without Confirm and say "Done"; "copy these 8 files to <folder>" becomes one "Confirm all
(8)" card of 8 `drive_copy_file` proposals whose `file_id`s come from the links. Skipped without `ZER0_LIVE=1`.

## Deploy (Cloud Run, via GitHub Actions)

Same pattern as tools0: Cloud Run service `zer0` in `ai-agent-boilerplate0`, one instance always on (it is every agent's sign-in; the minimum of 1 is set in the infra repo, `product_zer0.tf`, not by this deploy, which clears the per-revision minimum), database `zer0` on the
shared Cloud SQL instance `ai-agent-db` (created by the app on first boot as role `zer0_app`). It runs as
`zer0-run`, which can read only its own secrets. Secrets live in **Secret Manager**, named after the setting in lower case
with dashes (`ZER0_SLACK_BOT_TOKEN` -> `zer0-slack-bot-token`); rotate one by adding a version and redeploying. Other
settings are variables of the GitHub environment `production`:

| Name | Kind | What |
|---|---|---|
| `ZER0_SLACK_BOT_TOKEN` | Secret Manager | the Zer0 Slack app's bot token (`xoxb-`) |
| `ZER0_SLACK_SIGNING_SECRET` | Secret Manager | Slack app → Basic Information → Signing Secret |
| `ZER0_ANTHROPIC_API_KEY` | Secret Manager | or `ZER0_LLM_BASE_URL` + `ZER0_LLM_MODEL` (variables) + `ZER0_LLM_API_KEY` (GitHub secret) |
| `ZER0_MCP_TOKEN_<NAME>` (e.g. `ZER0_MCP_TOKEN_SALES0`) | Secret Manager (`zer0-mcp-token-<name>`), optional | the value set as that agent's MCP token on its own service; Zer0 calls a registry agent over MCP only when its token has a value |
| `ZER0_AGENT_USERS_<NAME>` | not set in production | **bootstrap fallback** only: while a Slack workspace's tenant has no owner, comma-separated Slack user ids who may use that agent. Once the tenant has an owner, agent roles decide |
| `ZER0_ADMIN_TOKEN` | Secret Manager, optional | bearer token for scripts on the read-only `/admin/turns` and `/admin/feedback/summary` (below), e.g. `openssl rand -hex 32`; unset = only an admin sign-in opens them |
| `ZER0_PUBLIC_URL` | variable, optional | Zer0's public base URL: token issuer, links, Google redirect `<url>/auth/google/callback`. Default (deploy) the Cloud Run URL |
| `ZER0_GOOGLE_CLIENT_ID` | variable, optional | Google OAuth client (Web application) for signing in to Zer0. Setting it turns Google sign-in on and makes the next one required |
| `ZER0_GOOGLE_CLIENT_SECRET` | Secret Manager | that client's secret |
| `ZER0_SIGNING_KEY` | Secret Manager, **required** | PKCS#8 RSA private key (PEM, ≥ 2048 bits) that signs every token: `openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048`. Unset = an ephemeral key per start, allowed only when `ZER0_PUBLIC_URL` is localhost (else Zer0 does not start) |
| `ZER0_SIGNING_KEY_ID` | variable, optional | the key's `kid`; default its JWK thumbprint. Change it with the key |
| `ZER0_DEFAULT_TENANT` | variable, optional | default `smalltech`: the tenant the first Slack workspace seen and the bootstrap owners belong to |
| `ZER0_BOOTSTRAP_OWNERS` | variable, optional | comma-separated Google emails; the first to sign in becomes owner of the default tenant, only while it has never had an owner |
| `ZER0_OPERATORS` | variable, optional | comma-separated Google emails of Zer0's operators: they set tenants' auto-join domains and manage OIDC clients (bootstrap owners who own the default tenant are operators too) |
| `ZER0_OIDC_CLIENTS` | variable, optional | adds or overrides sign-in clients on top of the registry (local runs): `name=redirect_uri[ uri...];name=...`. Production takes them from `agents.json` |
| `ZER0_AGENT_LINK_SCOPES` | variable, optional | overrides the scopes each agent offers on the agent-links page; default: each registry agent's `offers_scopes` |
| `ZER0_GITHUB_APP_ID`, `ZER0_GITHUB_APP_SLUG`, `ZER0_GITHUB_CLIENT_ID` | variables, optional | Zer0's GitHub App (SMA-202). With the two secrets below, tenant admins connect GitHub at `/admin/t/<tenant>/connections` and agents borrow tokens (agent link to `github`) |
| `ZER0_GITHUB_APP_KEY` | secret `zer0-github-app-key`, optional | the GitHub App's private key (PEM) |
| `ZER0_GITHUB_CLIENT_SECRET` | secret `zer0-github-client-secret`, optional | the GitHub App's OAuth client secret (checks who installed the app) |
| `ZER0_FIGMA_CONNECTIONS_KEY` | secret `zer0-figma-connections-key`, optional | encrypts the tenant Figma tokens (spec/identity.md C.6), base64 of 32 bytes; default: `ZER0_GOOGLE_CONNECTIONS_KEY`. With either set, tenant admins paste a Figma personal access token at `/admin/t/<tenant>/connections` and agents borrow it (agent link to `figma`, scope `figma:read`) |
| `ZER0_LINKEDIN_CONNECTIONS_KEY` | secret `zer0-linkedin-connections-key`, optional | encrypts each tenant's LinkedIn app secret and tokens (spec/identity.md C.7), base64 of 32 bytes; default: `ZER0_GOOGLE_CONNECTIONS_KEY`. Dormant unless `ZER0_LINKEDIN_ENABLED=true` (default off). Then, with either key set, tenant admins store their own LinkedIn app and connect a page at `/admin/t/<tenant>/connections`, and agents borrow it (agent link to `linkedin`, scopes `linkedin:post`, `linkedin:read`). `ZER0_LINKEDIN_VERSION` (variable, default `202511`) is the `LinkedIn-Version` header |
| `ZER0_OIDC_SECRET_<NAME>` (e.g. `ZER0_OIDC_SECRET_SALES0`, `_ACCOUNT0`, `_INBOX0`) | Secret Manager, optional | that client's secret, at least 32 characters (same value as `<AGENT>_ZER0_CLIENT_SECRET` on the agent: `account0-zer0-client-secret`, `inbox0-zer0-client-secret`); unset = generated on Zer0's admin page (shown once) |
| `ZER0_DATABASE_PASSWORD` | Secret Manager | generated once; to rotate: add a version, then `ZER0_DATABASE_PASSWORD=<new> deploy/deploy.sh --apply --step db-user` and deploy |
| `ZER0_LLM_MODEL` | variable, optional | the **starting** default model (default `claude-haiku-5-5`); after that the model is chosen on `/admin/models` without a redeploy |
| `ZER0_NO_CONFIRM_TOOLS` | variable, optional | small writes that run without Confirm: qualified tool names, comma separated (default in "In Slack: actions"); empty = every write needs Confirm |
| `ZER0_TICK_TOKEN` | Secret Manager (`zer0-tick-token`) | bearer of `POST /internal/tick` (retention purge, brief refreshes, watched items, nudges, roundups), e.g. `openssl rand -hex 32`; the deploy's `tick` step creates the Cloud Scheduler job `zer0-tick` (every 15 minutes) with it. Unset = 404, no briefs |
| `ZER0_BACKGROUND_BUDGET_USD` | variable, optional | monthly cap on background work (briefs, unasked-reply checks; nudges and roundups stop with it), default 50; 0 = no background work. Separate from `ZER0_MONTHLY_BUDGET_USD` |
| `ZER0_MESSAGE_RETENTION_DAYS` | variable, optional | days to keep stored channel messages; default 0 = forever |
| `ZER0_MCP_SERVERS` | local runs only | overrides the registry's MCP servers: `name=url,...` (e.g. `tools0=http://localhost:8080/mcp`) |
| `ZER0_AGENTS_FILE` | local runs only | another registry file instead of the one in the image; `none` = no agents |

One-time, by someone with IAM rights: `deploy/deploy.sh --apply --step wif`, then `--step db-user`, . The service is reached at
`https://zer0.smalltech.in` (Cloud Run domain mapping; the `run.app` URL is turned off)
(above).
Deploy: GitHub → Actions → Deploy → Run workflow (or `gh workflow run deploy.yml --ref <branch>`). The workflow
checks out the `web/` submodule; `deploy/deploy.sh --apply` runs `git submodule update --init --recursive` itself
and refuses to deploy without `web/code`.

**Agents (registry):** every agent is listed once in `src/main/resources/agents.json` (spec/agent-standard.md):
name, URL, MCP URL, sign-in redirect URIs, agent-to-agent tools and scopes. Zer0 reads it at start; the deploy mounts
each listed agent's `zer0-mcp-token-<name>` and `zer0-oidc-secret-<name>` when they have a value. To add an agent:
add its entry, add its name to `zer0_agents` in infra (`platform_runtime_accounts.tf`, creates the two secrets), put
the values in, deploy. Operators see every agent, whether Zer0 calls it, and its `/health` on `/admin/agents`.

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

## Use Zer0 from Claude (SMA-225)

1. A tenant admin turns on **Claude** on `/admin/t/<tenant>`.
2. Each person adds the connector `https://zer0.smalltech.in/mcp`:
   - **claude.ai / Desktop:** Settings → Connectors → Add custom connector. On Team and Enterprise plans an org
     owner adds it.
   - **Claude Code:** `claude mcp add --transport http zer0 https://zer0.smalltech.in/mcp`, then `/mcp` to sign in.
3. They sign in with Google, pick the organisation and click **Allow**. Claude then sees the tools of the agents
   they have roles for, such as `tools0__github_search`.
4. People can disconnect on `/me`.

Details: spec/identity.md › D.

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

**Borrowing GitHub (code0).** An OIDC client does not need to be an MCP agent to borrow a connection: connect GitHub
on `/admin/t/<tenant>/connections`, then on Agent links add `code0 → github`, tick `github:read github:code.write
github:repo.create` and **Enable**. code0 needs no MCP registration for this. `github:code.write` lets it push
branches and open pull requests, `github:repo.create` lets it create repositories; both need the editor role on code0.

**Borrowing Figma and Drive (content0).** On `/admin/t/<tenant>/connections` paste a Figma personal access token
with read scopes (Figma section, **Connect Figma**; **Replace token** / **Remove** later). On Agent links add
`content0 → figma` with `figma:read` and `content0 → google` with `google:drive.read`, and **Enable** both. A viewer
role on content0 is enough for both. content0 sends the lent Figma token in the header the answer names
(`figma_header`: `X-Figma-Token`) and asks again after `expires_in` (one hour).

**Borrowing a LinkedIn page (content0), dormant.** Off unless `ZER0_LINKEDIN_ENABLED=true` (spec/identity.md C.7). Each tenant uses its own LinkedIn app (LinkedIn Developers: associate it
with the company page, request the Community Management API, add `<ZER0_PUBLIC_URL>/admin/connections/linkedin/callback`
as an authorized redirect URL). On `/admin/t/<tenant>/connections` paste its client ID and secret (**Save app**), then
**Connect LinkedIn** as a page admin and choose the page. On Agent links add `content0 → linkedin` with
`linkedin:read` and `linkedin:post` (posting needs the editor role on content0) and **Enable**. The answer carries
`organization_urn` to post as; content0 asks again after `expires_in` (at most an hour). Without a refresh token
(Development tier) the page says "Reconnect before <date>" a week before the 60 days end.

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

## Manual Slack steps (channel manners)

Done by hand in Slack by a workspace admin, once, after the channel-manners release is deployed:

1. **Manifest:** https://api.slack.com/apps → Zer0 → App Manifest → paste `slack/manifest.yml` (adds the bot scope
   `reactions:write` for 👀 and the bot event `member_joined_channel` for the intro) → Save → **Reinstall to
   Workspace** (Slack asks to approve the new scope; until then 👀 and the intro silently fail).
2. **Rename the bot username docs0 → zer0:** the bot user shows as "Zer0" but its username is still "docs0".
   api.slack.com/apps → Zer0 → App Home → "Your App's Presence in Slack" → Edit → Display name `Zer0`, Default
   username `zer0` → Save, then reinstall if Slack asks. (Zer0 also answers to "docs0, …" meanwhile.)
3. **Give the whole team access:** on https://zer0.smalltech.in/admin/t/smalltech press "Link all Slack members" and
   give every member a role on each agent.
4. **Try it:** `/invite @Zer0` in a test channel (one intro line), "@Zer0 what's our refund window?" (short answer
   in the thread), then in that thread "Thanks <name>" to a teammate (silent) and "FYI @Zer0" (👀 only).

## Manual Slack steps (channel memory)

After the channel-memory release is deployed: https://api.slack.com/apps → Zer0 → App Manifest → paste
`slack/manifest.yml` again (adds the bot events `reaction_added` and `reaction_removed`; no new scope) → Save →
**Reinstall to Workspace**. Until then reactions on Zer0's messages are not seen; everything else works. The root
session creates the `zer0-tick-token` secret and runs the deploy that creates the `zer0-tick` scheduler job.
