# Agent design

**Pattern:** a single tool-using agent (orchestrator) over remote tools. Zer0's model plans and calls agent tools;
it does not search documents itself. tools0's `ask_docs` is itself an agent (search, read, verified quotes),
so the usual path is one `ask_docs` call, with `search_docs` / `read_document` for lookups that need control.

- **Model:** `claude-sonnet-5-5` by default (adaptive thinking, effort medium), or an OpenAI-compatible endpoint.
- **Tools:** discovered with `tools/list` from each configured MCP server at startup and refreshed every 10
  minutes; exposed to the model as `<server>__<tool>`. Arguments that carry access (`audience`, `conversation`,
  `asker_slack_id`) are removed from the schema the model sees and filled in by code. Tools meant for code
  (`record_feedback`, `submit_correction`) are not offered to the model.
- **Grounding:** the system prompt tells the model to answer company questions only from tool results, to keep
  tools0's wording of facts, to say when tools0 found nothing, and never to invent links. Sources shown to people
  come from tools0's citations, not from the model.
- **History:** the thread's earlier questions and Zer0 replies, oldest first (last 10 turns).
- **Failure:** a tool error goes back to the model as an error result; a model error or step limit ends in an
  apology in Slack, logged with the error.
- **Cost:** tokens × configured prices per turn; tools0's own cost is reported by tools0 and logged alongside.
