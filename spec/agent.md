# Agent design

**Pattern:** a single tool-using agent (orchestrator) over remote tools. Zer0's model plans and calls agent tools;
it does not search documents itself. tools0's `ask_docs` is itself an agent (search, read, verified quotes),
so the usual path is one `ask_docs` call, with `search_docs` / `read_document` for lookups that need control.

- **Model:** `claude-sonnet-5-5` by default (adaptive thinking, effort medium), or an OpenAI-compatible endpoint.
- **Tools:** discovered with `tools/list` from each configured MCP server at startup and refreshed every 10
  minutes; exposed to the model as `<server>__<tool>`. Arguments that carry access (`audience`, `conversation`,
  `asker_slack_id`) are removed from the schema the model sees and filled in by code. Tools meant for code
  (`record_feedback`, `submit_correction`) are not offered to the model. inbox0's `get_invoice_document` (document
  bytes, delegated-only for account0) is never offered to the model either; Zer0 offers inbox0's `list_mailboxes`
  and `find_invoices`, and account0's `month_summary` and `collect_month` (the latter is a change → Confirm card).
  Agent-to-agent calls (account0 → inbox0) do not pass through Zer0's model: Zer0 only sanctions them with the token
  exchange (identity.md › contract v1.1).
- **Who may use an agent:** decided by roles (spec/identity.md). The asker's Slack workspace gives the tenant, their
  Slack user the Zer0 user they linked (one-time link confirmed after Google sign-in; a matching email alone never
  links), and `agent_role` their role per agent. Guests and Slack Connect users get nothing. An agent is offered only with at least
  `viewer`; the check is in code (`AskerAccess.agents` → `AgentRegistry.modelToolsOf`): a tool of an agent the
  asker may not use is not in the list given to the model, so it cannot be called, and the system prompt names only
  the allowed agents. Someone without a linked account gets no agents, except the tenant's default roles when their
  Slack email is in the tenant's domain and unknown to Zer0 (as `slack:<team>:<user>`, `linked: false`, no `email`),
  and a private one-time link.
  While a tenant has never had an owner, the legacy lists `ZER0_AGENT_USERS_<NAME>` (unset = everyone) decide
  instead (bootstrap fallback); a tenant that lost all its owners gets no agents. Confirm re-checks `editor`. tools0 additionally filters
  by the conversation's audience.
- **Identity on every call:** each `tools/call` carries `X-Zer0-Identity`, a JWT minted for that call and that agent
  (aud = agent, the asker's roles for it, tenant, sub, email, name, slack_user_id; 300 s), next to the agent's
  bearer token. The agents verify it and enforce roles per tool (viewer for reads, editor for changes).
- **Grounding:** the system prompt tells the model to answer company questions only from tool results, to keep
  tools0's wording of facts, to say when tools0 found nothing, and never to invent links. Sources shown to people
  come from tools0's citations, not from the model.
- **History:** the thread's earlier questions and Zer0 replies, oldest first (last 10 turns).
- **Failure:** a tool error goes back to the model as an error result; a model error or step limit ends in an
  apology in Slack, logged with the error.
- **Cost:** tokens × configured prices per turn; tools0's own cost is reported by tools0 and logged alongside.

- **Tuning:** every turn's question, reply, tool calls and 👍/👎 are in Postgres; the owner reads them with
  `GET /admin/turns` and `GET /admin/feedback/summary` (bearer `ZER0_ADMIN_TOKEN`, see architecture.md) to find the
  answers that were rated down and which agent was behind them.

## Actions need confirmation (phase 2)

- A tool is read-only only when the server announces `annotations.readOnlyHint: true`; anything else (including no
  annotations) is treated as changing something.
- The model never runs such a tool. Zer0 records a proposal (server, tool, the final arguments with injected context,
  a summary) in `pending_call`, tells the model "Not done yet: the person must confirm first", and shows **Confirm** /
  **Cancel** buttons under the reply. Only the asker may decide; requests expire after 1 hour; a click claims the row
  atomically (`PENDING` → `RUNNING`/`CANCELLED`), so a double click runs the call once. The outcome is posted in the
  thread and stored (`DONE`/`FAILED`, `result_url`, `error`).
- A follow-up in a thread where an agent answered is first checked (one cheap forced-tool model call,
  `classify_reply`) for being a correction; if so it goes to the agent's `submit_correction`, not to the model. The
  check's tokens are logged on the turn, so the monthly budget counts them.
- A `stale_warning` in an `ask_docs` result is shown as "⚠️ …" under the sources.
