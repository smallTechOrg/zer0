# Zer0

Zer0 is smallTech's **master agent**: the one assistant people talk to in Slack. It answers by calling the other
agents of the Zer0 ensemble over **MCP**, and over time it will act in tools such as Linear and Trello. Each agent
stays focused: **tools0** knows the company's documentation; Zer0 owns the conversation.

## Who uses it

smallTech's team, in their Slack workspace: @mention Zer0 in a channel or DM it.

## Phase 1: the Slack front door, backed by tools0

- @mention or DM → Zer0 replies **in the thread**, starting with a status message that is replaced by the reply.
- Zer0's model decides which agent tools to use; in Phase 1 those are tools0's `ask_docs`, `search_docs` and
  `read_document`.
- **Who may see what is decided in code, not by the model.** Zer0 builds the audience exactly as tools0 did for
  Slack (DM: the asker; private channel: every human member, at least two; public or unknown channel: nobody, so
  shared knowledge only) and injects it, with the thread and the asker, into every tools0 call.
- The reply lists tools0's sources (titles linked) and carries 👍/👎 buttons that go to tools0 as feedback.
- Follow-up questions in the thread keep the conversation's history.
- Every question, reply, tool call and cost is logged in Zer0's Postgres database (team prompts are logged).
- A monthly cost cap stops new answers when reached.

## Identity hub

Zer0 is also where people sign in: one Google sign-in for Zer0 and every agent, tenants (smallTech first) with
members and per-agent roles, and a signed identity on every agent call (spec/identity.md).

## Slack teammate (SMA-191, Phases 6–9)

Channel manners, actions without needless Confirms, channel memory and concrete proactive input:
spec/slack-teammate.md.

## Not in Phase 1

Linear and Trello actions (Phase 2: move drafting from tools0 to Zer0, with confirm buttons), other agents
(sales0, inbox0, data0, ... once they expose MCP), admin pages, multi-workspace install, corrections in
Slack (tools0's correction flow keeps running only in tools0's own bot; Zer0 adds it in Phase 2).
