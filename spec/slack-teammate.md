# Capability: Zer0 as a Slack teammate (SMA-191)

## What It Does

Zer0 behaves like a well-mannered teammate in DMs and in any channel it is invited to: it speaks only when addressed,
answers briefly, acts on small requests at once, remembers each channel, and offers only concrete, useful input.

Why: in the 10 days before 2026-12-10, 35 questions came from one person, p90 answer time was 38 s, and feedback was
1 up / 4 down. On Dec 2 in #zer0 Zer0 replied to messages meant for others ("Thanks Sai" → "You're welcome!"; "This
too. Not bad I would say" → asked what "this" meant; "FYI @Vartika" → listed its capabilities). Replies are long.

Phases: 6 = channel manners, 7 = actions, 8 = channel memory, 9 = proactive (spec/roadmap.md). How it is built:
spec/architecture.md › "Slack teammate (SMA-191)" and spec/agent.md › "Slack teammate (SMA-191)".

## Inputs

| Input | Type | Source | Required |
|---|---|---|---|
| Message in a DM with Zer0 | Slack event `message` (`channel_type: im`) | Slack | yes |
| Message in a channel or group DM Zer0 is in | Slack events `message`, `app_mention` | Slack | yes |
| Zer0 added to a channel | Slack event `member_joined_channel` (user = Zer0's bot user) | Slack | Phase 6 |
| Reaction on Zer0's message | Slack events `reaction_added`, `reaction_removed` | Slack | Phase 8 |
| Button click (👍/👎, Confirm, Cancel) | Slack interaction `block_actions` | Slack | yes |
| Channel switch (On / Quiet / Off) | form on the admin channels page | tenant owner or admin | Phase 6 |
| Model choice | form on the admin models page | Zer0 operator | Phase 7 |
| Periodic tick | `POST /internal/tick` | Cloud Scheduler, every 15 min | Phase 8 |

## Outputs

| Output | Type | Destination |
|---|---|---|
| Reply in the thread (or the DM) | Slack message, status line replaced by the answer | Slack |
| 👀 reaction | `reactions.add` on the message | Slack |
| Quiet / unquiet acknowledgement | one-line thread reply | Slack |
| One-line intro | top-level message, once per channel | Slack |
| Result of a small write | "Done: <link>" in the reply | Slack |
| Batch Confirm card and its results | one card, updated in place | Slack |
| Nudge | thread reply in the original thread | Slack (Phase 9) |
| Roundup | one top-level message in the channel | Slack (Phase 9) |
| Every decision on a message in Zer0's reach | turn row (`REPLIED`, `SILENT`, `EYES`, `QUIET`, ...) | Postgres, `/admin/turns` |
| Stored channel messages, channel briefs | rows | Postgres (Phase 8) |

## External Calls

| System | Operation | On Failure |
|---|---|---|
| Slack Web API | `chat.postMessage`, `chat.update`, `chat.postEphemeral`, `reactions.add`, `conversations.replies`, `conversations.info`, `conversations.history`, `users.info` | log and skip that step; never post more than intended |
| Model (router0, OpenAI-compatible) | addressed judgement, answers, briefs, proactive checks | judgement failure → silent (👀 for a mention); answer failure → the existing apology |
| Agents over MCP (tools0, sales0, ...) | reads, small writes, confirmed writes | the model is told the agent could not be reached; a failed write shows "❌ Couldn't do it: ..." |

## Business Rules

### Where Zer0 listens (Phase 6)

- DMs with Zer0: every message is for Zer0.
- Channels and group DMs Zer0 is a member of. Zer0 joins only when someone invites it (`/invite @Zer0`).
- DMs between other people are never seen (Slack does not send them).

### When Zer0 replies, stays silent or reacts 👀 (Phase 6)

The first matching rule decides, for a message in a channel or group DM:

1. From a bot or app, from Zer0 itself, or a system message (join, leave, edit, topic): ignored. A reply that is
   also sent to the channel (`thread_broadcast`) counts as a normal thread message.
2. The channel is **Off** (admin switch): silent. An @mention of Zer0 gets a note only the sender sees: "An admin
   has switched me off in this channel."
3. A quiet or unquiet command addressed to Zer0 (rule 4/6 addressing): applied and acknowledged in one line (see
   "Quiet").
4. @mention of Zer0 at the start of the message: **reply**. A bare @mention with no other text: one-line hint at top
   level; inside a thread, **reply** to the latest question there that is waiting for Zer0 (SMA-247).
5. @mention of Zer0 elsewhere in the message:
   - the text starts with "FYI", "cc", "fyi:", "looping in", "+" or ends with "cc @Zer0": **👀 only**, no text;
   - otherwise **judged**: reply or 👀 (never silent: Zer0 was tagged).
6. The message starts with Zer0's name ("Zer0", "zer0", "@Zer0" typed as text, "docs0", or "zero" followed by "," or
   ":"; optionally after "hey", "hi", "ok"): **reply**.
7. The message @mentions another person and not Zer0 ("FYI @Vartika"): **silent**.
8. The message is not in a thread Zer0 has posted in (including every top-level message): **silent**. "Posted in"
   means any Zer0 message in Slack's copy of the thread: an answer, its roundup as the thread's parent, or an unasked
   reply. Slack's copy is read for every thread message (SMA-247).
9. The message directly follows Zer0's own last reply in the thread, comes from the person Zer0 answered, and is a
   question (ends with "?"): **reply**.
10. The thread or the channel is **quiet**: **silent**.
11. Otherwise (a message in a thread Zer0 has posted in, not clearly addressed): **judged**: reply or silent. A reply
    only when the message is addressed to Zer0 or continues that person's conversation with Zer0. Talk between
    people, thanks to someone else, opinions and reactions ("This too. Not bad I would say") and thanks to Zer0 are
    silent. When the judgement fails or gives no answer: silent.

Judged means one cheap model check with the last 8 messages of the thread, each with the author's name
(spec/agent.md). A message is "in Zer0's reach" when it mentions Zer0 or is in a thread Zer0 has posted in; every
decision on such a message is logged as a turn (`REPLIED`, `SILENT`, `EYES`, `QUIET`, `OFF`), so the owner can audit
manners in `/admin/turns`. Other channel messages are not logged as turns.

A DM with Zer0 is never judged: every message gets a reply. Quiet commands in a DM are answered "I only reply in
DMs when you write to me." and change nothing.

### Quiet (Phase 6)

- Quiet means **no unasked input**: no judged replies (rule 11) and, from Phase 9, no proactive replies or nudges.
  Zer0 still answers when asked (rules 4, 5, 6, 9).
- Commands, addressed to Zer0 by @mention or name, case-insensitive: "quiet here", "be quiet", "stay quiet",
  "quiet in this thread", "quiet in this channel", "stop chiming in" → quiet; "speak up here", "you can chime in
  (here)", "unquiet" → back to normal.
- Scope: said inside a thread → that thread only, unless the text says "channel". Said at top level → the channel.
- **Decided:** "speak up here" said in a thread of a channel set to Quiet also sets the channel back to On. A
  thread-only unquiet would leave the thread silent, so the acknowledgement would be untrue.
- Acknowledgement (one line, in the thread): thread: "OK, I'll stay quiet in this thread unless someone asks me
  directly." Channel: "OK, I'll stay quiet in this channel unless someone asks me directly." Back to normal: "OK,
  I'll chip in here again when it helps."
- Anyone in the channel may quiet or unquiet. A channel an admin set to **Off** cannot be changed from Slack: Zer0
  answers the command privately with "An admin has switched me off in this channel."

### Admin channel switch (Phase 6)

- Page `/admin/t/<tenant>/channels`, for the tenant's owners and admins: every channel Zer0 is in or has heard from
  in that tenant's Slack workspace, with its name and a switch **On / Quiet / Off**, who set it and when.
- On: normal. Quiet: as above. Off: Zer0 does not post in the channel at all (rule 2), and no intro.
- A change takes effect on the next message. Every change is logged with the admin's Zer0 user id.

### Join intro (Phase 6)

- When Zer0 is added to a channel it posts one top-level line, once per channel ever (rejoining does not repeat it):
  "Hi, I'm Zer0. Ask me by @mentioning me or starting with “Zer0,”. Say “Zer0, quiet here” to keep me out of a
  thread."
- No intro in a channel set to Off.

### Length discipline (Phase 6)

- Default answer: 1–3 short lines, or a lead line plus at most 5 bullets. No greeting, no restating the question,
  no closing offer, no recap of what was said in the thread.
- More only when asked ("details", "explain", "full list", "step by step"), and then still at most ~15 lines.
- Status questions ("are you working?", "are you there?", "connected?", "what can you do?") get one line, e.g. "Yes,
  I'm here. I can check docs, sales, Linear, Trello and more. Just ask."
- Sources and buttons stay under the answer as today; they do not count as lines.

### Live progress line (Phase 6, batch progress Phase 7)

- A reply starts as one status line in the thread ("Thinking…"), updated in place at each step with what Zer0 is
  doing: "Asking tools0…", "Searching inbox0…", "Reading a document in tools0…", "Checking sales0…", and the step
  number from the second tool call on ("Searching inbox0… (step 3)"). At most one update a second; a change held
  back by that limit is shown with the next update.
- The answer replaces the line. A confirmed batch shows "Copying 3/8…" on the card while it runs (Phase 7).

### Actions (Phase 7)

- Zer0 opens a Google Doc, Sheet, Slides or Drive link given in the message directly, with the person's own Google
  access (not only documents in tools0's index). Until tools0 offers `open_google_file`, Zer0 says plainly it cannot
  open links directly yet and looks the file up by title with `search_docs` / `ask_docs` instead. Nothing breaks.
- Creating a Google Doc uses tools0's `drive_create_file` (kind doc). Copying uses `drive_copy_file`; Zer0 takes the
  `file_id` from the link: the segment after `/d/` (`.../d/<id>/edit`) or the `id=` parameter (`...open?id=<id>`).
- **Small writes run without Confirm**: comments (Google Doc, Linear, Trello), create a Linear issue or Trello card,
  assign, label, due date, status / move to a list. At most 5 per answer; more become one batch Confirm. The reply
  says what was done with links: "Done: <SMA-12>, commented on <Plan v2>."
- **Bigger writes** (anything not on the small-write list, e.g. creating or copying documents, deleting, bulk
  changes) need **one Confirm for the whole batch**, shown once under the reply ("Confirm all (8)" / "Cancel").
  Results are written on the same message, one line per item (✅ / ❌), never as new messages (SMA-189).
- **Any teammate** with editor access to the agent may press Confirm or Cancel, not only the asker. The action runs
  as the person who pressed Confirm, and the card says who did it.
- Ambiguity: Zer0 uses the thread and channel context first; if still unclear, it asks one short question with
  options ("Which board: *Sales* or *Ops*?"). It never guesses the target of a write.
- Model choice: the default model, claude-haiku-5-5, does everything (answers, deciding whether a message is for
  Zer0, briefs, nudges, roundups). The operator can change it and pick the optional reasoning model for multi-step
  work (claude-sonnet-5-5, or Opus, or none) on `/admin/models`. Only Anthropic models through router0. `ZER0_LLM_MODEL` only sets the
  default value; a change applies without a redeploy.

### Channel memory (Phase 8)

- One channel = one ongoing conversation. Zer0 stores every message of the channels it is in (from the join on, plus
  the last 30 days when it joins), with edits applied and deleted messages removed.
- Retention: `ZER0_MESSAGE_RETENTION_DAYS` (0 = keep forever, the default). Older messages are deleted at the next
  tick.
- Messages from bots and apps (Trello, Linear, GitHub notifications) are stored but marked as noise and left out of
  context and briefs.
- A **channel brief** per channel, at most ~1500 characters: purpose, people (name and role as seen), ongoing topics
  (at most 5), open asks (who asked whom, what, when, link to the thread), and how the channel likes answers.
  Refreshed at a tick when 30+ new messages or 24 h with new messages have passed. Used as context for every
  answer in that channel, never in another channel. Admins see it on the channels page.
- Learning: 👍/👎, reactions on Zer0's messages, and replies such as "too long" feed "how the channel likes
  answers" at the next refresh.
- DMs with Zer0 are one ongoing conversation: the last 10 exchanges plus a summary of older ones.
- Updates are on demand only ("daily update", "weekly update", "metrics for X"), answered from channel memory and
  the agents. No scheduled reports.

### Proactive input (Phase 9)

- Only with something concrete: an existing doc, issue or card, a duplicate, a missed date, a number. Never opinions,
  summaries or recaps.
- Only as a thread reply, never top-level (the roundup below is the one exception the user asked for).
- Not in quiet threads or channels, not in Off channels. At most 3 unasked replies per channel per day, and none
  within 2 h of the previous one in that channel.
- Each unasked reply is at most 2 lines and links the concrete item.
- **Decided:** a message is considered only if it passes, in order: not noise, not a DM, not blank, not addressed to
  Zer0 ("zer0" or "docs0"; "zero" does not count here), a concrete hook, an author linked to a Zer0 account (the
  read runs as that person), channel mode exactly On, thread not quiet, the limits, the background budget.
- **Decided:** a concrete hook is a link, a tracker id (ENG-42, #123), or 6+ words with a digit or a concrete-thing
  word (bug, issue, card, doc, proposal, invoice, deadline, due, pricing, customer, follow-up, weekdays, months,
  again, back, broken and similar).
- **Decided:** limits: at most 1 unasked reply per thread, ever; at most 3 per channel per UTC day; at least 2 h
  between two in a channel; one check per thread at a time.
- **Decided:** a reply is dropped if it is NONE, longer than 2 lines or 600 characters, contains @here, @channel,
  @everyone or a user-group ping, has no link, or has a link that did not appear in a successful tool result of that run.

### Nudges (Phase 9)

- Watched items: Linear issues, Trello cards, sales0 companies and Google Docs/Sheets that appeared in a channel
  thread or that Zer0 created there, and open asks from the channel brief.
- Stale rules: Linear issue not done with no update for 7 days; Trello card with no activity for 7 days and not in a
  done list; a watched sales0 company with an overdue follow-up (from sales0 `due_follow_ups` and
  `company_details`); an ask or a review request with no reply or reaction from the person asked for 2 working days.
- If tools0 does not offer `linear_get_issue` or `trello_get_card`, Zer0 skips the check for those items: no error,
  no guessing. It still tracks them and nudges only on what it can verify (sales0 follow-ups, asks, review requests).
- Urgent (a due date today or past, not done): posted at the next tick in working hours, in the original thread,
  mentioning the owner.
- Everything else: only in the channel's roundup, at most weekly (6+ days since the last), at a lull (no message in
  the channel for 2 h, working hours), skipped when nothing matters. One top-level message listing at most 8 items,
  each linked to its original thread.
- An item is nudged at most once a week and at most twice in total.
- Nudge text is short and concrete: "<@Sai> SMA-12 “Fix login” has had no update for 9 days (In Progress). Still
  on?"
- **Decided (security):** nudge and roundup texts escape every outside value (titles, list names, company names,
  assignees, ask text) for Slack mrkdwn, and link only https URLs with no "|", "<", ">" or spaces. Unasked replies
  and nudges never contain @here, @channel, @everyone or user-group pings.
- **Decided:** what is watched. Linear only from linear.app URLs (bare ids are not matched); Trello from `/c/` card
  URLs; sales0 from `/companies/<id>` links and from companies named as a whole word in the channel in the last 30
  days; Google files are tracked but never nudged.
- **Decided:** sales0 company names found in channel text count only if at least 4 characters, not on the stop-list
  (linear, google, slack, notion, trello, apple, stripe, figma, zoom, open, team, sales), and present as written in
  sales0 (capitalised) as a whole word.
- **Decided:** asks. The person asked is the brief's Slack id, else the only person mentioned; otherwise the ask is
  skipped. An ask closes on a reply from that person or when a newer brief drops it. A review request is an ask with
  review, PR, take a look, approve or sign-off in it. Unanswered asks have no due date, so they only go to the roundup.
- **Decided:** owner. Calls run as the item's owner: the linked author who posted it, or for Zer0's own result the
  newest human before it in the thread. Owner not linked, or no role on the agent → the item is skipped.
- **Decided:** who is mentioned. Linear/Trello: the assignee, matched by email to a linked Slack user, else the owner.
  sales0: the assignee if their name matches exactly one Slack user in the thread, else the owner with ", assigned to
  X".
- **Decided:** sales0 gets one `due_follow_ups` call per item owner per tick, run as that owner and cached per owner;
  one person's list is never used for another person's item. `company_details` only when that owner's list was cut
  off.
- **Decided:** timing. Scanning runs every tick; checks, urgent nudges and roundups only in working hours (constants
  in code). Every step checks the background budget first; a cap of 0 or a spent cap also stops nudges. An item is
  re-checked at most every 4 h, at most 40 per tick, and acted on only if checked in the last 24 h. At most 3 urgent
  nudges per channel per tick.
- **Decided:** a lull is 2 h with no non-noise human message. Being listed in a roundup counts as a nudge.

### Budgets

- Answering (answers, addressed judgements, correction checks): the existing monthly cap
  `ZER0_MONTHLY_BUDGET_USD` (default 50).
- Background work (briefs, proactive checks, roundups): its own cap `ZER0_BACKGROUND_BUDGET_USD` (default 50), from
  Phase 8. When reached, background work stops until the next month (UTC); answers continue. Spend this month is shown
  on the channels page. **Decided:** 0 turns background work off (unlike `ZER0_MONTHLY_BUDGET_USD`, where 0 means no
  cap).

### Access

- The whole team may use Zer0. This is done with existing features, as a manual step by an owner: on
  `/admin/t/smalltech` press "Link all Slack members" and give every member a role on every agent.

### Manual Slack steps (not automated)

- **Phase 6 app config:** add the bot scope `reactions:write` and the bot event `member_joined_channel` (both in
  `slack/manifest.yml`): api.slack.com/apps → Zer0 → App Manifest → paste → Save → Reinstall to Workspace.
- **Phase 8 app config:** add the bot events `reaction_added` and `reaction_removed` the same way.
- **Rename the bot username docs0 → zer0:** the bot user U0CK2QZ0HLY shows as "Zer0" but its username is still
  "docs0" (one app; tools0 uses the same token). api.slack.com/apps → Zer0 → App Home → "Your App's Presence in
  Slack" → Edit → Display name "Zer0", Default username "zer0" → Save, then reinstall if Slack asks.

> **Assumed:** the Slack app in use matches `slack/manifest.yml` today (it already subscribes `message.channels`,
> `message.groups`, `message.im`, `message.mpim` and has `channels:history`, `groups:history`, `reactions:read`). If
> it does not, pasting the updated manifest adds them.

> **Assumed:** a group DM that includes Zer0 is treated like a channel (addressed rules apply), not like a DM.

> **Decided (SMA-247):** a bare @mention in a thread means "answer the question above" and gets a reply; at top level
> it gets the one-line hint. (It used to get 👀, which people read as Zer0 not working.)

> **Assumed:** "docs0" counts as Zer0's name (people still see that username until the rename), and "zero" only with
> a "," or ":" after it, so "zero chance" is not an address.

> **Assumed:** on joining a channel Zer0 reads back the last 30 days of messages (Phase 8), so the brief starts with
> context.

> **Assumed:** the Linear and Trello tools live in tools0 (as `linear_create_issue` and `trello_create_card` do today),
> so the small-write list names `tools0__...` tools. A small write tools0 does not offer yet (an update or comment
> tool) is simply absent from Zer0's tool list until tools0 ships it.

> **Assumed:** working hours for nudges and roundups are Monday to Friday, 09:30–19:00 Asia/Kolkata.

> **Assumed:** the roundup is one top-level message (the user asked for it "in the relevant channel"); all other
> proactive posts are thread replies.

## Success Criteria

Phase 6 (asserted by `ChannelMannersTest` with a scripted model and by `LiveChannelMannersCheck` with the real model
through router0; scenarios in spec/roadmap.md › Phase 6):

- [ ] "Thanks Sai" from Vartika to Sai in a thread Zer0 replied in → no message, no reaction; turn `SILENT`.
- [ ] "This too. Not bad I would say" in such a thread → no message, no reaction; turn `SILENT`.
- [ ] "FYI @Vartika" in such a thread → silent, and the model is not called.
- [ ] "FYI @Zer0" → 👀 reaction only, no message, and the model is not called; a judged passing tag → 👀 only.
- [ ] "@Zer0 how long do monthly customers have for a refund?" → a reply in the thread of at most 3 lines and 400
      characters.
- [ ] "and for annual plans?" from the person Zer0 just answered → a reply without the judgement; "what about annual
      plans then" → a judged reply.
- [ ] "Zer0, quiet here" in a thread → one-line acknowledgement; the next unaddressed message there → silent without
      a model call; an @mention there → a reply.
- [ ] "are you working?" in a DM and "@Zer0 are you connected?" → one-line reply, at most 200 characters.
- [ ] Zer0 added to a channel → exactly one intro line; added again → nothing.
- [ ] Channel set Off on the admin page → an @mention gets only the private note; only owners/admins can change it
      (CSRF checked).
- [ ] The status line shows the agent and step for each tool call before the answer replaces it.

Phase 7:

- [ ] A Google Doc link in "@Zer0 what does this doc say about pricing? <link>" → tools0 `open_google_file` called
      with that URL, answer from its text. With `open_google_file` not offered → one line saying Zer0 cannot open
      links directly yet, then an answer from `search_docs` / `ask_docs` by title; no error.
- [ ] "comment on <doc> that the numbers are out of date" → `comment_google_doc` runs without a Confirm card; the reply
      shows "Done:" with the link.
- [ ] Copying 8 files → one "Confirm all (8)" card; a teammate who is not the asker confirms; the card shows
      "Copying n/8…" then 8 result lines on the same message.
- [ ] Changing the default model on `/admin/models` changes the model of the next answer without a restart.

Phase 8:

- [ ] Every human and bot message in a channel Zer0 is in is stored; an edit updates it; a delete removes it; bot
      messages are marked noise.
- [ ] A channel brief is written after 30 messages and appears in the next answer's context in that channel only.
- [ ] Messages older than `ZER0_MESSAGE_RETENTION_DAYS` (when > 0) are deleted at the tick.
- [ ] Background spend stops at `ZER0_BACKGROUND_BUDGET_USD` while answers continue.

Phase 9:

- [ ] A thread message naming a topic that matches an existing Linear issue → one thread reply linking it; an opinion
      message → nothing.
- [ ] An overdue Trello card watched from a thread → a nudge in that thread at the next tick in working hours, once.
- [ ] `linear_get_issue` / `trello_get_card` not offered → no Linear or Trello nudge and no error; an overdue sales0
      follow-up and an unanswered ask are still nudged.
- [ ] A stale item that is not urgent → only in the weekly roundup at a lull; a channel with nothing → no roundup.
- [ ] Quiet threads and Off channels get no unasked replies and no nudges.

## Who is asking (SMA-234)

Every answer's first message names the person asking, just before the question:
`Asked by: <name> (<email>, Slack <@U…>)`. Name and email come from the linked Zer0 account, else from the Slack
profile when it checked out. The name is cut to one line and stripped of background tags. The prompt tells the model
that "me", "my" and "I" mean this person and to pass `"me"` to tools that accept it (tools0 resolves it from the
X-Zer0-Identity it already receives), otherwise the person's email.

## Posting in a channel (SMA-247)

Zer0's answer always goes in the thread. When the person asks it to post, announce or let the channel know something,
the model calls Zer0's own tool `slack__post_in_channel`. It posts one new top-level message in the channel where the
question was asked, at once and without Confirm (the person is in that channel), and the message ends with
"Posted by Zer0, asked by @person". `@channel`, `@here` and `@everyone` are dropped from it. The link shows under the
reply as "Done:". The tool is not offered in DMs, to Claude, or in proactive checks. Posting into another channel is
not supported yet.
