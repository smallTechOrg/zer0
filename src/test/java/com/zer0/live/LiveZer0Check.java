package com.zer0.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.zer0.agent.AnthropicLlmClient;
import com.zer0.agent.Zer0Agent;
import com.zer0.config.Zer0Properties;
import com.zer0.mcp.AgentRegistry;
import com.zer0.mcp.McpClient;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Real model, real tools0 over MCP. Skipped unless ZER0_LIVE=1 with ZER0_ANTHROPIC_API_KEY, ZER0_TOOLS0_URL (default
 * http://localhost:8080/mcp) and ZER0_MCP_TOKEN_TOOLS0 in the environment, so the normal gate never spends money.
 */
@EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
class LiveZer0Check {

    @Test
    void answersACompanyQuestionThroughTools0WithSources() {
        var env = System.getenv();
        AgentRegistry registry = new AgentRegistry(List.of(new McpClient("tools0",
                env.getOrDefault("ZER0_TOOLS0_URL", "http://localhost:8080/mcp"), env.get("ZER0_MCP_TOKEN_TOOLS0"))),
                Clock.systemUTC());
        var settings = new Zer0Properties.Model(env.get("ZER0_ANTHROPIC_API_KEY"), "claude-sonnet-5-5", null, null,
                null, new BigDecimal("3"), new BigDecimal("15"), 8);
        Zer0Agent agent = new Zer0Agent(new AnthropicLlmClient(settings.anthropicApiKey(), settings.anthropicModel()),
                registry, settings, Clock.systemUTC());
        List<String> progress = new ArrayList<>();

        Zer0Agent.Reply reply = agent.answer(
                "Which buyers should we approach first for AI training outreach, according to our outreach strategy?",
                List.of(), new AgentRegistry.CallContext(null, null, "ULIVE"), progress::add);

        System.out.println("LIVE outcome=" + reply.outcome() + " steps=" + reply.steps() + " tools=" + reply.tools()
                + " in=" + reply.inputTokens() + " out=" + reply.outputTokens() + " cost=" + reply.costUsd()
                + " tools0Cost=" + reply.agentCostUsd() + " error=" + reply.error());
        System.out.println("LIVE progress=" + progress);
        System.out.println("LIVE reply:\n" + reply.text());
        reply.sources().forEach(s -> System.out.println("LIVE source: " + s.title() + " " + s.url()));
        System.out.println("LIVE interactions=" + reply.interactions());

        assertThat(reply.outcome()).isEqualTo(Zer0Agent.Outcome.REPLIED);
        assertThat(reply.tools()).isNotEmpty();
        assertThat(reply.sources()).isNotEmpty();
        assertThat(reply.interactions()).isNotEmpty();
    }
}
