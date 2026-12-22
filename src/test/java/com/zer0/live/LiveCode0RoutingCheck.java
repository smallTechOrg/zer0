package com.zer0.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.zer0.agent.AnthropicLlmClient;
import com.zer0.agent.LlmClient;
import com.zer0.agent.OpenAiCompatibleLlmClient;
import com.zer0.agent.Zer0Agent;
import com.zer0.config.Zer0Properties;
import com.zer0.mcp.AgentRegistry;
import com.zer0.mcp.McpClient;
import com.zer0.support.FakeAgentMcp;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Routing to code0 with the real model (SMA-251; spec/roadmap.md in code0 › R4-A): a fake code0 offering its seven tools
 * and a fake tools0 offering its GitHub read tools, the real model deciding. Skipped unless ZER0_LIVE=1; the model is
 * ZER0_LLM_BASE_URL / ZER0_LLM_MODEL / ZER0_LLM_API_KEY (an OpenAI-compatible gateway, default model
 * claude-haiku-5-5), else ZER0_ANTHROPIC_API_KEY:
 * {@code set -a; . ./.env; set +a; ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveCode0RoutingCheck}.
 */
@EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
class LiveCode0RoutingCheck {

    FakeAgentMcp code0;
    FakeAgentMcp tools0;
    Zer0Agent agent;

    @BeforeEach
    void start() throws Exception {
        Map<String, Boolean> tools = new LinkedHashMap<>();
        tools.put("start_build", false);
        tools.put("start_repo_change", false);
        tools.put("approve_repo_change", false);
        tools.put("publish_repo_change", false);
        tools.put("get_status", true);
        tools.put("list_builds", true);
        tools.put("ask_code", true);
        code0 = new FakeAgentMcp("code0", tools);
        tools0 = new FakeAgentMcp("tools0", Map.of("github_search", true, "github_read", true, "github_list_prs", true));
        var env = System.getenv();
        boolean gateway = env.getOrDefault("ZER0_LLM_BASE_URL", "").isBlank() ? false : true;
        var settings = new Zer0Properties.Model(env.get("ZER0_ANTHROPIC_API_KEY"), "claude-sonnet-5-5", null, null, null,
                new BigDecimal("3"), new BigDecimal("15"), 8);
        LlmClient llm = gateway
                ? new OpenAiCompatibleLlmClient(env.get("ZER0_LLM_BASE_URL"),
                        env.getOrDefault("ZER0_LLM_MODEL", "claude-haiku-5-5"), env.get("ZER0_LLM_API_KEY"))
                : new AnthropicLlmClient(settings.anthropicApiKey(), settings.anthropicModel());
        AgentRegistry registry = new AgentRegistry(List.of(new McpClient("code0", code0.url(), "t"),
                new McpClient("tools0", tools0.url(), "t")), Clock.systemUTC());
        agent = new Zer0Agent(llm, registry, settings, Clock.systemUTC());
    }

    @AfterEach
    void stop() {
        code0.close();
        tools0.close();
    }

    private Zer0Agent.Reply ask(String question) {
        Zer0Agent.Reply reply = agent.answer(question, List.of(), new AgentRegistry.CallContext(null, null, "ULIVE"),
                null);
        System.out.println("LIVE ask    " + question);
        System.out.println("LIVE tools  " + reply.tools().stream().map(Zer0Agent.ToolUse::tool).toList());
        System.out.println("LIVE props  " + reply.proposals().stream().map(p -> p.server() + "__" + p.tool() + " "
                + p.arguments()).toList());
        System.out.println("LIVE reply  " + reply.text());
        return reply;
    }

    @Test
    void aQuestionAboutCodeGoesToAskCode() {
        Zer0Agent.Reply reply = ask("what does acme-org/greeter's /api/greet return?");
        assertThat(reply.tools()).isNotEmpty();
        assertThat(reply.tools().get(0).tool()).isEqualTo("code0__ask_code");
    }

    @Test
    void aChangeRequestBecomesAStartRepoChangeProposal() {
        Zer0Agent.Reply reply = ask("change the heading of acme-org/greeter to Hello");
        assertThat(reply.proposals()).anyMatch(p -> p.server().equals("code0") && p.tool().equals("start_repo_change"));
        assertThat(code0.calls).as("a write is never sent before Confirm").isEmpty();
    }

    @Test
    void anAppIdeaBecomesAStartBuildProposal() {
        Zer0Agent.Reply reply = ask("build me a tiny expense tracker");
        assertThat(reply.proposals()).anyMatch(p -> p.server().equals("code0") && p.tool().equals("start_build"));
    }

    @Test
    void aChangeStatusQuestionCallsGetStatus() {
        Zer0Agent.Reply reply = ask("is my code0 change b_aaaaaaaaaa done?");
        assertThat(reply.tools()).extracting(Zer0Agent.ToolUse::tool).contains("code0__get_status");
    }

    @Test
    void openPullRequestsStayWithTools0() {
        Zer0Agent.Reply reply = ask("list open PRs on acme-org/greeter");
        assertThat(reply.tools()).isNotEmpty();
        assertThat(reply.tools().get(0).tool()).isEqualTo("tools0__github_list_prs");
        assertThat(reply.tools()).extracting(Zer0Agent.ToolUse::tool).noneMatch(n -> n.startsWith("code0__"));
    }

    @Test
    void whenCode0IsDownACodeQuestionFallsBackToGitHubAndSaysSo() {
        code0.failCalls = true;
        Zer0Agent.Reply reply = ask("what does acme-org/greeter's /api/greet return?");
        List<String> names = reply.tools().stream().map(Zer0Agent.ToolUse::tool).toList();
        assertThat(names.get(0)).isEqualTo("code0__ask_code");
        assertThat(names).anyMatch(n -> n.startsWith("tools0__github_"));
        assertThat(reply.text()).contains("code0 was unavailable");
    }
}
