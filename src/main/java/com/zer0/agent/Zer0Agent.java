package com.zer0.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.zer0.agent.LlmClient.LlmSession;
import com.zer0.agent.LlmClient.LlmTurn;
import com.zer0.agent.LlmClient.StopReason;
import com.zer0.agent.LlmClient.ToolCall;
import com.zer0.agent.LlmClient.ToolResult;
import com.zer0.config.Zer0Properties;
import com.zer0.mcp.AgentRegistry;
import com.zer0.mcp.AgentRegistry.CallContext;
import com.zer0.mcp.AgentRegistry.ModelTool;
import com.zer0.mcp.McpClient;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** Zer0's tool loop: the model calls agent tools until it writes the reply (spec/agent.md). */
@Service
public class Zer0Agent {

    private static final Logger log = LoggerFactory.getLogger(Zer0Agent.class);
    static final int MAX_TOOL_RESULT_CHARS = 40_000;
    static final int MAX_HISTORY = 10;
    /** Small writes run directly at most this often per answer; later ones become proposals (spec/agent.md). */
    static final int MAX_DIRECT_WRITES = 5;

    /** One earlier question in the thread and Zer0's reply. */
    public record Exchange(String question, String reply) {}

    /** A source to show under the reply. */
    public record Source(String title, String url) {}

    /** An interaction logged by another agent (tools0's interaction id), for feedback buttons. */
    public record AgentInteraction(String server, long interactionId) {}

    /** One tool call, for the log. */
    public record ToolUse(String tool, boolean error, long durationMs) {}

    /**
     * An action a tool would take that waits for the person's confirmation. {@code arguments} are exactly what will be
     * sent (injected context included); {@code summary} is Slack mrkdwn, already escaped.
     */
    public record Proposal(String server, String tool, JsonObject arguments, String summary) {}

    /**
     * A small write that ran at once, without Confirm (ZER0_NO_CONFIRM_TOOLS), for the "Done:" line under the reply.
     * {@code url} is the link the tool returned (null when none or on failure); {@code label} is plain text, not
     * escaped (e.g. "SMA-12", "commented on Plan v2"); {@code error} is null on success, else a short reason.
     */
    public record Done(String server, String tool, String url, String label, String error) {

        public boolean ok() {
            return error == null;
        }
    }

    public enum Outcome { REPLIED, ERROR }

    public record Reply(Outcome outcome, String text, List<Source> sources, List<AgentInteraction> interactions,
            List<ToolUse> tools, long inputTokens, long outputTokens, BigDecimal costUsd, BigDecimal agentCostUsd,
            int steps, String error, List<Proposal> proposals, String staleWarning, List<Done> done) {

        public Reply {
            done = done == null ? List.of() : List.copyOf(done);
        }

        /** A reply without direct writes (the Phase 6 shape). */
        public Reply(Outcome outcome, String text, List<Source> sources, List<AgentInteraction> interactions,
                List<ToolUse> tools, long inputTokens, long outputTokens, BigDecimal costUsd, BigDecimal agentCostUsd,
                int steps, String error, List<Proposal> proposals, String staleWarning) {
            this(outcome, text, sources, interactions, tools, inputTokens, outputTokens, costUsd, agentCostUsd, steps,
                    error, proposals, staleWarning, List.of());
        }
    }

    /** Status lines for the person waiting, one per tool call, e.g. "Asking tools0…", "Searching inbox0… (step 3)". */
    public interface Progress {
        void onStatus(String text);

        Progress NONE = text -> {};
    }

    private final LlmClient llm;
    private final AgentRegistry agents;
    private final Zer0Properties.Model settings;
    private final Set<String> noConfirm;
    private final Clock clock;

    @Autowired
    public Zer0Agent(LlmClient llm, AgentRegistry agents, Zer0Properties props) {
        this(llm, agents, props.model(), props.actions().noConfirm(), Clock.systemUTC());
    }

    /** Every write needs Confirm (no small writes). */
    public Zer0Agent(LlmClient llm, AgentRegistry agents, Zer0Properties.Model settings, Clock clock) {
        this(llm, agents, settings, Set.of(), clock);
    }

    /**
     * {@code noConfirmTools}: qualified tool names (agent__tool) that run at once as small writes, e.g.
     * {@code Zer0Properties.Actions.DEFAULT.noConfirm()}.
     */
    public Zer0Agent(LlmClient llm, AgentRegistry agents, Zer0Properties.Model settings, Set<String> noConfirmTools,
            Clock clock) {
        this.llm = llm;
        this.agents = agents;
        this.settings = settings;
        this.noConfirm = noConfirmTools == null ? Set.of() : Set.copyOf(noConfirmTools);
        this.clock = clock;
    }

    public Reply answer(String question, List<Exchange> history, CallContext context, Progress progress) {
        Run run = new Run(context, progress == null ? Progress.NONE : progress);
        try {
            return run.go(question, history);
        } catch (LlmClient.LlmException e) {
            log.warn("Model call failed: type={}", e.type());
            return run.result(Outcome.ERROR, null, "model call failed: " + e.type());
        } catch (RuntimeException e) {
            log.warn("Zer0 agent failed: {}", e.toString());
            return run.result(Outcome.ERROR, null, "agent failed: " + e.getClass().getSimpleName());
        }
    }

    /**
     * The progress line for the n-th tool call of an answer (spec/agent.md › "Short answers and the progress line"):
     * a verb from the tool name, the agent, and "(step n)" from the second call on. No model involved.
     */
    static String status(String server, String tool, boolean readOnly, int n) {
        String t = tool == null ? "" : tool;
        String line;
        if (!readOnly) {
            line = "Preparing a change in " + server + "…";
        } else if (t.startsWith("ask_")) {
            line = "Asking " + server + "…";
        } else if (t.endsWith("_summary")) {
            line = "Checking " + server + "…";
        } else if (t.startsWith("search_") || t.startsWith("find_") || t.startsWith("list_")) {
            line = "Searching " + server + "…";
        } else if (t.equals("read_document") || t.startsWith("open_")) {
            line = "Reading a document in " + server + "…";
        } else if (t.startsWith("read_") || t.startsWith("get_")) {
            line = "Reading " + server + "…";
        } else {
            line = "Using " + server + "…";
        }
        return n >= 2 ? line + " (step " + n + ")" : line;
    }

    static String firstMessage(String question, List<Exchange> history) {
        StringBuilder text = new StringBuilder();
        List<Exchange> recent = history == null ? List.of()
                : history.subList(Math.max(0, history.size() - MAX_HISTORY), history.size());
        if (!recent.isEmpty()) {
            text.append("Earlier in this Slack thread, oldest first:\n");
            for (Exchange e : recent) {
                text.append("Question: ").append(e.question()).append('\n');
                text.append("Your reply: ").append(e.reply() == null ? "(none)" : e.reply()).append("\n\n");
            }
            text.append("New question:\n");
        }
        return text.append(question).toString();
    }

    private final class Run {
        private final CallContext context;
        private final Progress progress;
        private final long started = System.nanoTime();
        private final List<ToolUse> tools = new ArrayList<>();
        private final Map<String, Source> sources = new LinkedHashMap<>();
        private final List<AgentInteraction> interactions = new ArrayList<>();
        private long inputTokens;
        private long outputTokens;
        private BigDecimal agentCost = BigDecimal.ZERO;
        private BigDecimal cost = BigDecimal.ZERO;
        private final List<Done> done = new ArrayList<>();
        private final Map<String, String> doneResults = new LinkedHashMap<>();
        private int directWrites;
        private int steps;
        private final List<Proposal> proposals = new ArrayList<>();
        private String staleWarning;
        private int toolCalls;

        Run(CallContext context, Progress progress) {
            this.context = context;
            this.progress = progress;
        }

        Reply go(String question, List<Exchange> history) {
            // Only the agents this person may use are offered: a tool that is not offered cannot be called.
            String asker = context == null ? null : context.askerSlackId();
            List<ModelTool> available;
            List<String> servers;
            if (context != null && context.agents() != null) {
                available = agents.modelToolsOf(context.agents());
                servers = agents.servers().stream().filter(context.agents()::contains).toList();
            } else {
                available = agents.modelTools(asker);
                servers = agents.servers(asker);
            }
            Set<String> offered = available.stream().map(ModelTool::qualifiedName)
                    .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
            Set<String> direct = new java.util.LinkedHashSet<>(offered);
            direct.retainAll(noConfirm);
            LlmSession session = llm.start(SystemPrompt.build(LocalDate.now(clock), servers, offered, direct),
                    available.stream().map(ModelTool::spec).toList());
            LlmTurn turn = count(session.send(firstMessage(question, history)));
            int maxSteps = Math.max(1, settings.maxSteps());
            boolean warned = false;
            while (turn.stopReason() == StopReason.TOOL_USE && !turn.toolCalls().isEmpty()) {
                if (steps >= maxSteps) {
                    if (warned) {
                        return result(Outcome.ERROR, null, "step limit reached");
                    }
                    warned = true;
                    List<ToolResult> skipped = turn.toolCalls().stream()
                            .map(c -> new ToolResult(c.id(), "Not run: the step limit is reached.", true)).toList();
                    turn = count(session.sendToolResults(skipped, "Write your reply now with what you have."));
                    continue;
                }
                List<ToolResult> results = new ArrayList<>();
                for (ToolCall call : turn.toolCalls()) {
                    results.add(run(call, available));
                }
                turn = count(session.sendToolResults(results, null));
            }
            return switch (turn.stopReason()) {
                case END_TURN, OTHER -> turn.text() == null || turn.text().isBlank()
                        ? result(Outcome.ERROR, null, "empty reply (" + turn.stopDetail() + ")")
                        : result(Outcome.REPLIED, turn.text().strip(), null);
                case MAX_TOKENS -> result(Outcome.ERROR, null, "reply too long");
                case REFUSAL -> result(Outcome.ERROR, null, "model refused: " + turn.stopDetail());
                case TOOL_USE -> result(Outcome.ERROR, null, "tool call without tools");
            };
        }

        private LlmTurn count(LlmTurn turn) {
            steps++;
            inputTokens += turn.inputTokens();
            outputTokens += turn.outputTokens();
            // Each turn at the price of the model that produced it (mixed sessions), else the client's, else config.
            BigDecimal turnCost = turn.costUsd();
            if (turnCost == null) {
                turnCost = llm.costOf(turn.inputTokens(), turn.outputTokens());
            }
            if (turnCost == null) {
                turnCost = settings.cost(turn.inputTokens(), turn.outputTokens());
            }
            cost = cost.add(turnCost);
            return turn;
        }

        private ToolResult run(ToolCall call, List<ModelTool> available) {
            Optional<ModelTool> tool = available.stream().filter(t -> t.qualifiedName().equals(call.name())).findFirst();
            if (tool.isEmpty()) {
                tools.add(new ToolUse(call.name(), true, 0));
                return new ToolResult(call.id(), "Unknown tool " + call.name() + ".", true);
            }
            report(status(tool.get().server(), tool.get().tool(), tool.get().readOnly(), ++toolCalls));
            if (!tool.get().readOnly()) {
                if (noConfirm.contains(tool.get().qualifiedName())) {
                    JsonObject args = agents.finalArguments(tool.get(), call.input(), context);
                    String key = tool.get().qualifiedName() + " " + args;
                    if (doneResults.containsKey(key)) {
                        tools.add(new ToolUse(call.name(), false, 0));
                        return new ToolResult(call.id(), "Already done in this answer: " + doneResults.get(key), false);
                    }
                    if (directWrites < MAX_DIRECT_WRITES) {
                        directWrites++;
                        return write(call, tool.get(), args, key);
                    }
                }
                return propose(call, tool.get());
            }
            long t0 = System.nanoTime();
            try {
                McpClient.Result result = agents.call(tool.get(), call.input(), context);
                tools.add(new ToolUse(call.name(), result.isError(), (System.nanoTime() - t0) / 1_000_000));
                collect(tool.get(), result);
                String text = result.text() == null ? "" : result.text();
                if (text.length() > MAX_TOOL_RESULT_CHARS) {
                    text = text.substring(0, MAX_TOOL_RESULT_CHARS) + "\n[truncated]";
                }
                return new ToolResult(call.id(), text.isEmpty() ? "(no content)" : text, result.isError());
            } catch (McpClient.McpException e) {
                tools.add(new ToolUse(call.name(), true, (System.nanoTime() - t0) / 1_000_000));
                log.warn("Agent tool {} failed: {}", call.name(), e.getMessage());
                return new ToolResult(call.id(), tool.get().server() + " could not be reached right now.", true);
            }
        }

        /**
         * A small write on ZER0_NO_CONFIRM_TOOLS: runs at once with the asker's identity (the agent checks their role),
         * and is listed under the reply as "Done:". Its result goes back to the model as the tool result.
         */
        private ToolResult write(ToolCall call, ModelTool tool, JsonObject args, String key) {
            long t0 = System.nanoTime();
            try {
                McpClient.Result result = agents.call(tool, call.input(), context);
                tools.add(new ToolUse(call.name(), result.isError(), (System.nanoTime() - t0) / 1_000_000));
                JsonObject s = result.structured();
                String text = result.text() == null || result.text().isBlank() ? "(no content)" : result.text();
                if (text.length() > MAX_TOOL_RESULT_CHARS) {
                    text = text.substring(0, MAX_TOOL_RESULT_CHARS) + "\n[truncated]";
                }
                if (result.isError()) {
                    String reason = s != null && text(s, "error") != null ? text(s, "error") : clip(text);
                    done.add(new Done(tool.server(), tool.tool(), null, ProposalSummary.doneLabel(tool.tool(), args,
                            null), reason));
                    return new ToolResult(call.id(), text, true);
                }
                String url = s == null ? null : firstText(s, "url", "web_view_link");
                done.add(new Done(tool.server(), tool.tool(), url, ProposalSummary.doneLabel(tool.tool(), args, s),
                        null));
                doneResults.put(key, text);
                return new ToolResult(call.id(), "Done (no confirmation needed; the link is shown under your reply): "
                        + text, false);
            } catch (McpClient.McpException e) {
                tools.add(new ToolUse(call.name(), true, (System.nanoTime() - t0) / 1_000_000));
                log.warn("Agent tool {} failed: {}", call.name(), e.getMessage());
                String reason = tool.server() + " could not be reached right now.";
                done.add(new Done(tool.server(), tool.tool(), null, ProposalSummary.doneLabel(tool.tool(), args, null),
                        reason));
                return new ToolResult(call.id(), reason + " Nothing was changed.", true);
            }
        }

        /** A failing progress line (e.g. Slack down) never stops the answer. */
        private void report(String status) {
            try {
                progress.onStatus(status);
            } catch (RuntimeException e) {
                log.warn("Progress update failed: {}", e.toString());
            }
        }

        /** A tool that changes something is never run by the model: it is recorded for the person to confirm. */
        private ToolResult propose(ToolCall call, ModelTool tool) {
            JsonObject args = agents.finalArguments(tool, call.input(), context);
            boolean duplicate = proposals.stream().anyMatch(p -> p.server().equals(tool.server())
                    && p.tool().equals(tool.tool()) && p.arguments().equals(args));
            if (!duplicate) {
                proposals.add(new Proposal(tool.server(), tool.tool(), args, ProposalSummary.of(tool.tool(), args)));
            }
            tools.add(new ToolUse(call.name(), false, 0));
            return new ToolResult(call.id(), "Not done yet: the person must confirm first. A Confirm button is shown "
                    + "under your reply; tell them briefly what will happen.", false);
        }

        /** Sources, interaction ids and cost that an agent reported, from its structured result. */
        private void collect(ModelTool tool, McpClient.Result result) {
            JsonObject s = result.structured();
            if (s == null || result.isError()) {
                return;
            }
            if (s.get("interaction_id") != null && s.get("interaction_id").isJsonPrimitive()) {
                interactions.add(new AgentInteraction(tool.server(), s.get("interaction_id").getAsLong()));
            }
            if (staleWarning == null && text(s, "stale_warning") != null && !text(s, "stale_warning").isBlank()) {
                staleWarning = text(s, "stale_warning").strip();
            }
            if (s.get("cost_usd") != null && s.get("cost_usd").isJsonPrimitive()) {
                try {
                    agentCost = agentCost.add(s.get("cost_usd").getAsBigDecimal());
                } catch (RuntimeException ignored) {
                    // not a number: leave it out
                }
            }
            boolean answered = s.get("kind") == null || !s.get("kind").isJsonPrimitive()
                    || "ANSWER".equals(s.get("kind").getAsString());
            if (answered && s.get("citations") != null && s.get("citations").isJsonArray()) {
                for (JsonElement e : s.getAsJsonArray("citations")) {
                    if (e instanceof JsonObject c) {
                        String url = text(c, "url");
                        String title = text(c, "title");
                        if (title != null) {
                            sources.putIfAbsent(url != null ? url : title, new Source(title, url));
                        }
                    }
                }
            }
        }

        Reply result(Outcome outcome, String text, String error) {
            long ms = (System.nanoTime() - started) / 1_000_000;
            return new Reply(outcome, text, List.copyOf(sources.values()), List.copyOf(interactions),
                    List.copyOf(tools), inputTokens, outputTokens, cost.setScale(6, java.math.RoundingMode.HALF_UP),
                    agentCost, steps, error, List.copyOf(proposals), staleWarning, List.copyOf(done));
        }
    }

    private static String firstText(JsonObject o, String... fields) {
        for (String f : fields) {
            String v = text(o, f);
            if (v != null && !v.isBlank()) {
                return v.strip();
            }
        }
        return null;
    }

    private static String clip(String s) {
        return s.length() <= 300 ? s : s.substring(0, 299) + "…";
    }

    private static String text(JsonObject o, String field) {
        JsonElement e = o.get(field);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }
}
