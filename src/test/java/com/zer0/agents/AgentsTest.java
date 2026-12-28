package com.zer0.agents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonParser;
import com.zer0.identity.OidcClients;
import com.zer0.mcp.AgentRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class AgentsTest {

    /** The real registry file is valid: every agent https, every redirect URI accepted by Zer0. */
    @Test
    void shippedRegistryIsValid() {
        Agents agents = Agents.load("");
        assertThat(agents.names()).contains("tools0", "sales0", "cloud0", "router0", "chatbot0", "account0", "inbox0",
                "scraper0", "code0", "mail0");
        agents.redirectUris().values().forEach(uris -> assertThat(uris).allMatch(OidcClients::validRedirectUri));
        assertThat(agents.find("router0").orElseThrow().healthUrl()).isEqualTo("https://api.router0.smalltech.in/health");
        assertThat(agents.find("sales0").orElseThrow().healthUrl()).isEqualTo("https://sales0.smalltech.in/health");
        assertThat(agents.codeOnlyTools()).contains("get_invoice_document");
        assertThat(agents.offeredScopes()).containsEntry("inbox0", List.of("inbox0:invoices.read"));
        assertThat(agents.find("scraper0").orElseThrow().mcp()).isEqualTo("https://scraper0.smalltech.in/mcp");
        assertThat(agents.find("content0").orElseThrow().mcp())
                .isEqualTo("https://content0-production-a23rjysfbq-uc.a.run.app/mcp");
        assertThat(agents.redirectUris().get("content0")).containsExactly(
                "https://content0-production-a23rjysfbq-uc.a.run.app/auth/zer0/callback",
                "https://content0.smalltech.in/auth/zer0/callback",
                "https://content0-staging-a23rjysfbq-uc.a.run.app/auth/zer0/callback");
        Agents.Agent code0 = agents.find("code0").orElseThrow();
        assertThat(code0.mcp()).isEqualTo("https://code0.smalltech.in/mcp");
        assertThat(code0.healthUrl()).isEqualTo("https://code0.smalltech.in/health");
        assertThat(agents.redirectUris().get("code0")).containsExactly("https://code0.smalltech.in/auth/zer0/callback")
                .allMatch(OidcClients::validRedirectUri);
        // mail0 has no MCP server yet: sign-in only.
        Agents.Agent mail0 = agents.find("mail0").orElseThrow();
        assertThat(mail0.mcp()).isNull();
        assertThat(mail0.healthUrl()).isEqualTo("https://mail0.smalltech.in/health");
        assertThat(agents.redirectUris().get("mail0")).containsExactly("https://mail0.smalltech.in/auth/zer0/callback");
    }

    @Test
    void noneMeansNoAgents() {
        assertThat(Agents.load("none").all()).isEmpty();
    }

    @Test
    void rejectsBadEntries() {
        assertThatThrownBy(() -> Agents.parse(JsonParser.parseString(
                "{\"agents\":[{\"name\":\"Bad Name\",\"url\":\"https://x\"}]}").getAsJsonObject()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> Agents.parse(JsonParser.parseString(
                "{\"agents\":[{\"name\":\"a0\",\"url\":\"http://x\"}]}").getAsJsonObject()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> Agents.parse(JsonParser.parseString(
                "{\"agents\":[{\"name\":\"a0\",\"url\":\"https://x\"},{\"name\":\"a0\",\"url\":\"https://y\"}]}")
                .getAsJsonObject())).isInstanceOf(IllegalStateException.class);
    }

    /** Without ZER0_MCP_SERVERS, Zer0 calls exactly the registry agents that have an MCP URL and a token. */
    @Test
    void mcpClientsComeFromRegistryAndTokens() {
        Agents agents = Agents.load("");
        MockEnvironment env = new MockEnvironment().withProperty("ZER0_MCP_TOKEN_SALES0", "t1")
                .withProperty("ZER0_MCP_TOKEN_SCRAPER0", "t2").withProperty("ZER0_MCP_TOKEN_INBOX0", " ");
        var props = new com.zer0.config.Zer0Properties(null, null, null, new com.zer0.config.Zer0Properties.Mcp(""),
                null, null);
        AgentRegistry registry = new AgentRegistry(props, env, agents);
        // inbox0's token is blank; agents without a token are not called.
        assertThat(registry.servers()).containsExactly("sales0", "scraper0");
    }

    @Test
    void mcpServersSettingOverridesRegistry() {
        MockEnvironment env = new MockEnvironment().withProperty("ZER0_MCP_TOKEN_SALES0", "t1");
        var props = new com.zer0.config.Zer0Properties(null, null, null,
                new com.zer0.config.Zer0Properties.Mcp("tools0=http://localhost:8080/mcp"), null, null);
        assertThat(new AgentRegistry(props, env, Agents.load("")).servers()).containsExactly("tools0");
    }
}
