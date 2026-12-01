package com.zer0.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.zer0.config.Zer0Properties;
import com.zer0.mcp.AgentRegistry;
import com.zer0.mcp.McpClient;
import com.zer0.support.FakeMcpServer;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class Zer0AgentTest {

    FakeMcpServer server;
    AgentRegistry registry;
    final Zer0Properties.Model settings = new Zer0Properties.Model("k", "claude-sonnet-5-5", null, null, null,
            new BigDecimal("2"), new BigDecimal("10"), 3);

    @BeforeEach
    void start() throws Exception {
        server = new FakeMcpServer();
        registry = new AgentRegistry(List.of(new McpClient("tools0", server.url(), "t")), Clock.systemUTC());
    }

    @AfterEach
    void stop() {
        server.close();
    }

    /** A model that keeps calling ask_docs forever. */
    static LlmClient looping(AtomicInteger calls) {
        return new LlmClient() {
            @Override
            public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                return new LlmSession() {
                    @Override
                    public LlmTurn send(String userText) {
                        return next();
                    }

                    @Override
                    public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                        return next();
                    }

                    private LlmTurn next() {
                        int n = calls.incrementAndGet();
                        return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("c" + n, "tools0__ask_docs",
                                Map.of("question", "again"))), 1_000_000, 0, "tool_use");
                    }
                };
            }

            @Override
            public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                throw new UnsupportedOperationException();
            }
        };
    }

    @Test
    void stopsAtTheStepLimitWithAnErrorAndCountsCostForEveryCall() {
        AtomicInteger calls = new AtomicInteger();
        Zer0Agent agent = new Zer0Agent(looping(calls), registry, settings, Clock.systemUTC());

        Zer0Agent.Reply reply = agent.answer("q", List.of(), new AgentRegistry.CallContext(null, null, "U1"), null);

        assertThat(reply.outcome()).isEqualTo(Zer0Agent.Outcome.ERROR);
        assertThat(reply.error()).isEqualTo("step limit reached");
        assertThat(server.calls).hasSize(2); // 3 model turns allow 2 rounds of tool calls
        assertThat(reply.costUsd()).isEqualByComparingTo(new BigDecimal(2L * reply.steps()));
        assertThat(reply.sources()).extracting(Zer0Agent.Source::title).containsExactly("Refund policy 2026");
    }

    @Test
    void historyIsSentOldestFirstAndCappedAtTen() {
        List<Zer0Agent.Exchange> history = new java.util.ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            history.add(new Zer0Agent.Exchange("q" + i, "a" + i));
        }
        String message = Zer0Agent.firstMessage("now?", history);

        assertThat(message).doesNotContain("Question: q1\n").doesNotContain("Question: q2\n").contains("Question: q3\n")
                .contains("Question: q12\n").endsWith("New question:\nnow?");
        assertThat(message.indexOf("q3")).isLessThan(message.indexOf("q12"));
    }

    @Test
    void aToolThatChangesSomethingIsNeverCalledOnlyProposedWithTheFinalArguments() {
        List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        LlmClient model = new LlmClient() {
            @Override
            public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                return new LlmSession() {
                    @Override
                    public LlmTurn send(String userText) {
                        return new LlmTurn(StopReason.TOOL_USE, "", List.of(
                                new ToolCall("c1", "tools0__linear_create_issue",
                                        Map.of("team", "Engineering", "title", "Fix <login>", "asker_slack_id", "UEVIL")),
                                new ToolCall("c2", "tools0__linear_create_issue",
                                        Map.of("team", "Engineering", "title", "Fix <login>", "asker_slack_id", "UEVIL"))),
                                10, 1, "tool_use");
                    }

                    @Override
                    public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                        results.forEach(r -> seen.add(r.content() + "|error=" + r.isError()));
                        return new LlmTurn(StopReason.END_TURN, "I'll create it once you confirm.", List.of(), 10, 1, "end_turn");
                    }
                };
            }

            @Override
            public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
                throw new UnsupportedOperationException();
            }
        };
        Zer0Agent agent = new Zer0Agent(model, registry, settings, Clock.systemUTC());

        Zer0Agent.Reply reply = agent.answer("file it", List.of(), new AgentRegistry.CallContext(null, null, "U1"), null);

        assertThat(reply.outcome()).isEqualTo(Zer0Agent.Outcome.REPLIED);
        assertThat(server.calls).isEmpty(); // the tool was never called
        assertThat(seen).hasSize(2).allMatch(t -> t.startsWith("Not done yet: the person must confirm first")
                && t.endsWith("error=false"));
        assertThat(reply.proposals()).hasSize(1); // the identical second call is not a second proposal
        var proposal = reply.proposals().get(0);
        assertThat(proposal.server()).isEqualTo("tools0");
        assertThat(proposal.tool()).isEqualTo("linear_create_issue");
        assertThat(proposal.arguments().get("asker_slack_id").getAsString()).isEqualTo("U1");
        assertThat(proposal.arguments().get("team").getAsString()).isEqualTo("Engineering");
        assertThat(proposal.summary()).isEqualTo("*Create Linear issue* in Engineering: “Fix &lt;login&gt;”");
    }
}
