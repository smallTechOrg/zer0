package com.zer0.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonParser;
import com.zer0.agent.LlmClient.LlmSession;
import com.zer0.agent.LlmClient.LlmTurn;
import com.zer0.agent.LlmClient.StopReason;
import com.zer0.agent.LlmClient.ToolCall;
import com.zer0.agent.LlmClient.ToolResult;
import com.zer0.agent.LlmClient.ToolSpec;
import com.zer0.config.Zer0Properties;
import com.zer0.mcp.AgentRegistry;
import com.zer0.mcp.McpClient;
import com.zer0.support.FakeAgentMcp;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** code0 joins the registry (SMA-251): the routing lines in the prompt, and what Zer0 does with code0's tools. */
class Code0RoutingTest {

    static final LocalDate TODAY = LocalDate.of(2026, 12, 22);
    static final List<String> ALL_CODE0 = List.of("code0__start_build", "code0__start_repo_change",
            "code0__approve_repo_change", "code0__publish_repo_change", "code0__get_status", "code0__list_builds",
            "code0__ask_code");
    static final String GITHUB_END = "ask them for their login once.\n";
    static final String HEADER = "- Code tasks go to code0 (its tools start with code0__):";
    static final String FALLBACK = "- Only when a code0 tool result says code0 could not be reached";

    final List<AutoCloseable> open = new ArrayList<>();
    final Zer0Properties.Model settings = new Zer0Properties.Model("k", "claude-sonnet-5-5", null, null, null,
            new BigDecimal("2"), new BigDecimal("10"), 6);

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable c : open) {
            c.close();
        }
    }

    static String prompt(Set<String> tools) {
        return SystemPrompt.build(TODAY, List.of("tools0", "code0"), tools, Set.of(), false);
    }

    static int count(String text, String needle) {
        return text.split(java.util.regex.Pattern.quote(needle), -1).length - 1;
    }

    // ---- 2. the prompt ----

    @Test
    void everyOfferedToolGetsItsLineAndTheFallbackOnceAfterTheGitHubBullet() {
        Set<String> tools = new LinkedHashSet<>(ALL_CODE0);
        tools.add("tools0__github_read");
        String p = prompt(tools);

        int github = p.indexOf(GITHUB_END);
        assertThat(github).isPositive();
        for (String line : List.of(HEADER, "call code0__start_build with the idea", "call \\\ncode0__start_repo_change",
                "call code0__get_status with the id", "then call code0__approve_repo_change with that change_id",
                "call code0__publish_repo_change.", "call code0__ask_code with the repo", FALLBACK)) {
            String flat = line.replace("\\\n", "");
            assertThat(count(p.replace("\n  ", " ").replace("\n", " "), flat.replace("\n", " ")))
                    .as(flat).isEqualTo(1);
        }
        assertThat(count(p, HEADER)).isEqualTo(1);
        assertThat(count(p, FALLBACK)).isEqualTo(1);
        assertThat(p.indexOf(HEADER)).as("directly after the GitHub bullet").isEqualTo(github + GITHUB_END.length());
        assertThat(p.indexOf(FALLBACK)).isGreaterThan(p.indexOf("code0__ask_code"));
        assertThat(p.indexOf("- Base every fact")).isGreaterThan(p.indexOf(FALLBACK));
        assertThat(p).contains("start your reply with \"code0 was unavailable, so I looked at GitHub directly.\"");
    }

    @Test
    void anOlderCode0GetsOnlyTheLinesOfItsTools() {
        String p = prompt(Set.of("code0__list_builds", "code0__get_build", "code0__start_build"));

        assertThat(count(p, HEADER)).isEqualTo(1);
        assertThat(p).contains("call code0__start_build with the idea");
        assertThat(count(p, FALLBACK)).isEqualTo(1);
        assertThat(p).doesNotContain("code0__ask_code").doesNotContain("code0__start_repo_change")
                .doesNotContain("code0__approve_repo_change").doesNotContain("code0__publish_repo_change")
                .doesNotContain("call code0__get_status");
        assertThat(p).as("list_builds is named only inside the get_status line").doesNotContain("code0__list_builds");
    }

    @Test
    void withoutCode0ToolsThePromptIsExactlyWhatItWasBefore() throws Exception {
        String golden = Files.readString(Path.of("src/test/resources/golden/system-prompt-before-code0.txt"));
        Set<String> tools = new java.util.TreeSet<>(
                Set.of("tools0__github_read", "tools0__ask_docs", "tools0__search_docs"));

        assertThat(SystemPrompt.build(TODAY, List.of("tools0"), tools, Set.of(), false)).isEqualTo(golden);
        assertThat(SystemPrompt.code0(tools)).isEmpty();
        assertThat(SystemPrompt.build(TODAY, List.of("tools0"), tools, Set.of(), false)).doesNotContain("code0");
    }

    // ---- 3. the agent with a scripted model ----

    /** A model that plays the given calls one turn each and keeps what it was shown. */
    static final class Script implements LlmClient {
        final List<List<ToolCall>> turns;
        final List<String> toolResults = new ArrayList<>();
        final List<ToolSpec> offered = new ArrayList<>();
        String system;
        int next;

        Script(List<List<ToolCall>> turns) {
            this.turns = turns;
        }

        @Override
        public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
            system = systemPrompt;
            offered.addAll(tools);
            return new LlmSession() {
                @Override
                public LlmTurn send(String userText) {
                    return turn();
                }

                @Override
                public LlmTurn sendToolResults(List<ToolResult> results, String note) {
                    results.forEach(r -> toolResults.add(r.content()));
                    return turn();
                }

                private LlmTurn turn() {
                    if (next < turns.size()) {
                        return new LlmTurn(StopReason.TOOL_USE, "", turns.get(next++), 10, 1, "tool_use");
                    }
                    return new LlmTurn(StopReason.END_TURN, "ok", List.of(), 10, 1, "end_turn");
                }
            };
        }

        @Override
        public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
            throw new UnsupportedOperationException();
        }
    }

    static ToolCall call(String id, String name, Map<String, Object> input) {
        return new ToolCall(id, name, input);
    }

    FakeAgentMcp code0() throws Exception {
        Map<String, Boolean> tools = new LinkedHashMap<>();
        tools.put("start_build", false);
        tools.put("start_repo_change", false);
        tools.put("approve_repo_change", false);
        tools.put("publish_repo_change", false);
        tools.put("get_status", true);
        tools.put("list_builds", true);
        tools.put("ask_code", true);
        FakeAgentMcp fake = new FakeAgentMcp("code0", tools);
        open.add(fake);
        return fake;
    }

    FakeAgentMcp tools0() throws Exception {
        FakeAgentMcp fake = new FakeAgentMcp("tools0", Map.of("github_read", true, "github_search", true));
        open.add(fake);
        return fake;
    }

    Zer0Agent agent(Script model, FakeAgentMcp code0, FakeAgentMcp tools0) {
        AgentRegistry registry = new AgentRegistry(List.of(new McpClient("code0", code0.url(), "t"),
                new McpClient("tools0", tools0.url(), "t")), Clock.systemUTC());
        return new Zer0Agent(model, registry, settings, Clock.systemUTC());
    }

    static final AgentRegistry.CallContext CONTEXT = new AgentRegistry.CallContext(null, null, "U1");

    @Test
    void askCodeRunsAtOnceAndItsTextGoesBackAsTheToolResult() throws Exception {
        FakeAgentMcp code0 = code0();
        code0.answers.put("ask_code", JsonParser.parseString("{\"answer\":\"It returns Hello, world.\"}")
                .getAsJsonObject());
        Script model = new Script(List.of(List.of(call("c1", "code0__ask_code",
                Map.of("repo", "acme-org/greeter", "question", "what does /api/greet return?")))));

        Zer0Agent.Reply reply = agent(model, code0, tools0()).answer("what does greeter return?", List.of(), CONTEXT,
                null);

        assertThat(code0.calls).extracting(c -> c.tool()).containsExactly("ask_code");
        assertThat(model.toolResults).singleElement().asString().contains("It returns Hello, world.");
        assertThat(reply.proposals()).isEmpty();
        assertThat(model.system).contains(HEADER).contains("call code0__ask_code with the repo");
    }

    @Test
    void repoChangeWritesBecomeProposalsAndAreNotSent() throws Exception {
        FakeAgentMcp code0 = code0();
        Script model = new Script(List.of(List.of(
                call("c1", "code0__start_repo_change", Map.of("repo", "acme-org/greeter", "request", "Say hello")),
                call("c2", "code0__approve_repo_change", Map.of("change_id", "b_aaaaaaaaaa", "plan_version", 2)))));

        Zer0Agent.Reply reply = agent(model, code0, tools0()).answer("do it", List.of(), CONTEXT, null);

        assertThat(code0.calls).isEmpty();
        assertThat(model.toolResults).hasSize(2).allMatch(t -> t.startsWith("Not done yet: the person must confirm first"));
        assertThat(reply.proposals()).extracting(p -> p.tool()).containsExactly("start_repo_change",
                "approve_repo_change");
        assertThat(reply.proposals().get(0).summary())
                .isEqualTo("*Change a repo with code0* in acme-org/greeter: “Say hello”");
        assertThat(reply.proposals().get(1).summary())
                .isEqualTo("*Approve code0's plan*: change b_aaaaaaaaaa, plan version 2");
    }

    @Test
    void whenCode0CannotBeReachedTheToolSaysSoAndTheGitHubToolStillRuns() throws Exception {
        FakeAgentMcp code0 = code0();
        code0.failCalls = true;
        FakeAgentMcp tools0 = tools0();
        Script model = new Script(List.of(
                List.of(call("c1", "code0__ask_code", Map.of("repo", "acme-org/greeter", "question", "q"))),
                List.of(call("c2", "tools0__github_read", Map.of("repo", "acme-org/greeter")))));

        agent(model, code0, tools0).answer("what does greeter do?", List.of(), CONTEXT, null);

        assertThat(model.toolResults.get(0)).isEqualTo("code0 could not be reached right now.");
        assertThat(tools0.calls).extracting(c -> c.tool()).containsExactly("github_read");
    }

    @Test
    void code0ThatListsNoToolsOffersNoCode0ToolAndNoCode0Line() throws Exception {
        FakeAgentMcp code0 = code0();
        code0.failList = true;
        Script model = new Script(List.of());

        agent(model, code0, tools0()).answer("hello", List.of(), CONTEXT, null);

        assertThat(model.offered).extracting(ToolSpec::name).noneMatch(n -> n.startsWith("code0__"))
                .contains("tools0__github_read");
        assertThat(model.system).doesNotContain("code0__").doesNotContain(HEADER).doesNotContain(FALLBACK)
                .contains("tools0__github_ tools");
    }

    @Test
    void theOfferedCode0ToolsMatchTheLinesInThePrompt() throws Exception {
        Script model = new Script(List.of());

        agent(model, code0(), tools0()).answer("hello", List.of(), CONTEXT, null);

        assertThat(model.offered).extracting(ToolSpec::name).containsAll(ALL_CODE0);
        assertThat(count(model.system, FALLBACK)).isEqualTo(1);
    }
}
