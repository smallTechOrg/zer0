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
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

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

    /** A model that calls these tools one per turn, then writes "Done.". */
    static LlmClient calling(List<String> toolNames, List<String> systemPrompts) {
        return new LlmClient() {
            @Override
            public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
                systemPrompts.add(systemPrompt);
                AtomicInteger i = new AtomicInteger();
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
                        int n = i.getAndIncrement();
                        if (n >= toolNames.size()) {
                            return new LlmTurn(StopReason.END_TURN, "Done.", List.of(), 1, 1, "end_turn");
                        }
                        Map<String, Object> input = toolNames.get(n).endsWith("read_document")
                                ? Map.of("document_id", 7)
                                : toolNames.get(n).endsWith("linear_create_issue")
                                        ? Map.of("team", "Engineering", "title", "t")
                                        : Map.of("question", "q", "query", "q");
                        return new LlmTurn(StopReason.TOOL_USE, "", List.of(new ToolCall("c" + n, toolNames.get(n),
                                input)), 1, 1, "tool_use");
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
    void progressShowsAVerbAndTheAgentPerToolCallWithTheStepFromTheSecondCallOn() {
        Zer0Properties.Model roomy = new Zer0Properties.Model("k", "claude-haiku-5-5", null, null, null,
                new BigDecimal("1"), new BigDecimal("5"), 8);
        List<String> progress = new java.util.ArrayList<>();
        Zer0Agent agent = new Zer0Agent(calling(List.of("tools0__ask_docs", "tools0__search_docs",
                "tools0__read_document", "tools0__linear_create_issue"), new java.util.ArrayList<>()), registry, roomy,
                Clock.systemUTC());

        Zer0Agent.Reply reply = agent.answer("q", List.of(), new AgentRegistry.CallContext(null, null, "U1"),
                progress::add);

        assertThat(reply.outcome()).isEqualTo(Zer0Agent.Outcome.REPLIED);
        assertThat(progress).containsExactly("Asking tools0…", "Searching tools0… (step 2)",
                "Reading a document in tools0… (step 3)", "Preparing a change in tools0… (step 4)");
    }

    @Test
    void statusVerbsFollowTheToolName() {
        assertThat(Zer0Agent.status("inbox0", "search_mail", true, 1)).isEqualTo("Searching inbox0…");
        assertThat(Zer0Agent.status("inbox0", "search_mail", true, 3)).isEqualTo("Searching inbox0… (step 3)");
        assertThat(Zer0Agent.status("sales0", "find_enquiries", true, 1)).isEqualTo("Searching sales0…");
        assertThat(Zer0Agent.status("tools0", "list_linear_teams", true, 1)).isEqualTo("Searching tools0…");
        assertThat(Zer0Agent.status("sales0", "get_pipeline_summary", true, 1)).isEqualTo("Checking sales0…");
        assertThat(Zer0Agent.status("cloud0", "weekly_cost_summary", true, 1)).isEqualTo("Checking cloud0…");
        assertThat(Zer0Agent.status("sales0", "get_enquiry", true, 2)).isEqualTo("Reading sales0… (step 2)");
        assertThat(Zer0Agent.status("tools0", "open_google_file", true, 1))
                .isEqualTo("Reading a document in tools0…");
        assertThat(Zer0Agent.status("tools0", "ask_docs", true, 1)).isEqualTo("Asking tools0…");
        assertThat(Zer0Agent.status("tools0", "comment_google_doc", false, 1))
                .isEqualTo("Preparing a change in tools0…");
        assertThat(Zer0Agent.status("router0", "usage", true, 1)).isEqualTo("Using router0…");
        assertThat(Zer0Agent.status("router0", null, true, 0)).isEqualTo("Using router0…");
    }

    @Test
    void aFailingProgressCallbackDoesNotStopTheAnswer() {
        Zer0Agent agent = new Zer0Agent(calling(List.of("tools0__ask_docs"), new java.util.ArrayList<>()), registry,
                settings, Clock.systemUTC());

        Zer0Agent.Reply reply = agent.answer("q", List.of(), new AgentRegistry.CallContext(null, null, "U1"), text -> {
            throw new IllegalStateException("slack down");
        });

        assertThat(reply.outcome()).isEqualTo(Zer0Agent.Outcome.REPLIED);
        assertThat(reply.text()).isEqualTo("Done.");
        assertThat(server.calls).hasSize(1);
    }

    @Test
    void anUnknownToolGetsNoProgressLine() {
        List<String> progress = new java.util.ArrayList<>();
        Zer0Agent agent = new Zer0Agent(calling(List.of("nobody__thing"), new java.util.ArrayList<>()), registry,
                settings, Clock.systemUTC());

        agent.answer("q", List.of(), new AgentRegistry.CallContext(null, null, "U1"), progress::add);

        assertThat(progress).isEmpty();
    }

    @Test
    void theSystemPromptSetsLengthDisciplineStatusAnswersAndThreadAwareness() {
        String prompt = SystemPrompt.build(java.time.LocalDate.of(2026, 12, 10), List.of("tools0", "sales0"));

        assertThat(prompt).contains("Agents available now: tools0, sales0.")
                .contains("1 to 3 short lines, or one lead line plus at most 5 bullets")
                .contains("No greeting, no restating the question, no closing offer")
                .contains("at most about 15 lines")
                .contains("\"are you working?\"").contains("exactly one line")
                .contains("answer only the new question").contains("Do not repeat or recap")
                .contains("Today is 2026-12-10.")
                .doesNotContain("%s");
        assertThat(SystemPrompt.build(java.time.LocalDate.of(2026, 12, 10), List.of()))
                .contains("Agents available now: none.");
    }

    /**
     * The real model answers briefly (spec/roadmap.md › Phase 6, S6, S10, S11) with the fake tools0. Needs ZER0_LIVE=1
     * and the model settings from .env (ZER0_LLM_API_KEY; ZER0_LLM_BASE_URL defaults to router0, ZER0_LLM_MODEL to
     * claude-haiku-5-5).
     */
    @Nested
    @EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
    class Live {

        Zer0Agent.Reply ask(String question, List<String> progress) {
            var env = System.getenv();
            Zer0Properties.Model live = new Zer0Properties.Model(null, null,
                    env.getOrDefault("ZER0_LLM_BASE_URL", "https://api.router0.smalltech.in/v1"),
                    env.getOrDefault("ZER0_LLM_MODEL", "claude-haiku-5-5"), env.get("ZER0_LLM_API_KEY"),
                    new BigDecimal("1"), new BigDecimal("5"), 8);
            Zer0Agent agent = new Zer0Agent(new OpenAiCompatibleLlmClient(live.baseUrl(), live.model(), live.apiKey()),
                    registry, live, Clock.systemUTC());
            Zer0Agent.Reply reply = agent.answer(question, List.of(),
                    new AgentRegistry.CallContext(null, null, "ULIVE"), progress::add);
            System.out.println("LIVE \"" + question + "\" -> " + reply.outcome() + " progress=" + progress
                    + " error=" + reply.error() + "\n" + reply.text());
            assertThat(reply.outcome()).isEqualTo(Zer0Agent.Outcome.REPLIED);
            return reply;
        }

        @Test
        void aStatusQuestionGetsOneShortLine() {
            Zer0Agent.Reply reply = ask("are you working?", new java.util.ArrayList<>());
            assertThat(reply.text().lines().filter(l -> !l.isBlank()).count()).isLessThanOrEqualTo(2);
            assertThat(reply.text().length()).isLessThanOrEqualTo(200);
        }

        @Test
        void aFactQuestionGetsAShortAnswerWithTheFactAndAProgressLine() {
            List<String> progress = new java.util.ArrayList<>();
            Zer0Agent.Reply reply = ask("how long do monthly customers have for a refund?", progress);
            assertThat(reply.text()).contains("21");
            assertThat(reply.text().lines().filter(l -> !l.isBlank()).count()).isLessThanOrEqualTo(3);
            assertThat(reply.text().length()).isLessThanOrEqualTo(400);
            assertThat(progress).isNotEmpty().first().isEqualTo("Asking tools0…");
        }
    }
}
