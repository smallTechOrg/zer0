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
