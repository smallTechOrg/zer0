package com.zer0.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonObject;
import com.zer0.support.FakeMcpServer;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class McpClientTest {

    FakeMcpServer server;

    @BeforeEach
    void start() throws Exception {
        server = new FakeMcpServer();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void initializesOnceListsToolsAndCallsThemWithTheToken() {
        McpClient client = new McpClient("tools0", server.url(), "d0-mcp-x");

        var listed = client.listTools();
        assertThat(listed).filteredOn(McpClient.Tool::readOnly).extracting(McpClient.Tool::name)
                .containsExactly("ask_docs", "search_docs", "read_document");
        assertThat(listed).extracting(McpClient.Tool::name)
                .containsExactly("ask_docs", "search_docs", "read_document", "linear_create_issue", "mystery_tool",
                        "submit_correction", "record_feedback");

        JsonObject args = new JsonObject();
        args.addProperty("question", "q");
        McpClient.Result result = client.callTool("ask_docs", args);

        assertThat(result.isError()).isFalse();
        assertThat(result.structured().get("interaction_id").getAsLong()).isEqualTo(41);
        assertThat(server.methods).containsExactly("initialize", "notifications/initialized", "tools/list", "tools/call");
        assertThat(server.calls.get(0).authorization()).isEqualTo("Bearer d0-mcp-x");
    }

    @Test
    void readsEventStreamResponsesAndKeepsTheSessionId() {
        server.eventStream = true;
        server.sessionId = "sess-1";
        McpClient client = new McpClient("other", server.url(), null);

        assertThat(client.listTools()).hasSize(7);
        assertThat(client.callTool("search_docs", new JsonObject()).structured().get("ok").getAsBoolean()).isTrue();
        assertThat(server.calls.get(0).authorization()).isNull();
    }

    @Test
    void aServerThatIsDownIsAnMcpExceptionAndTheRegistryOffersNoToolsForIt() {
        McpClient dead = new McpClient("dead", "http://127.0.0.1:1/mcp", "t");
        assertThatThrownBy(dead::listTools).isInstanceOf(McpClient.McpException.class).hasMessageContaining("dead")
                .hasMessageNotContaining("Bearer");

        AgentRegistry registry = new AgentRegistry(List.of(dead, new McpClient("tools0", server.url(), "t")),
                Clock.systemUTC());
        assertThat(registry.modelTools()).extracting(AgentRegistry.ModelTool::qualifiedName)
                .containsExactly("tools0__ask_docs", "tools0__search_docs", "tools0__read_document",
                        "tools0__linear_create_issue", "tools0__mystery_tool");
        assertThat(registry.status()).anySatisfy(s -> {
            assertThat(s.name()).isEqualTo("dead");
            assertThat(s.up()).isFalse();
        });
    }

    @Test
    void injectedArgumentsAreHiddenFromTheModelAndAlwaysFilledByCode() {
        AgentRegistry registry = new AgentRegistry(List.of(new McpClient("tools0", server.url(), "t")), Clock.systemUTC());
        AgentRegistry.ModelTool ask = registry.find("tools0__ask_docs").orElseThrow();

        assertThat(ask.spec().properties()).containsOnlyKeys("question");
        assertThat(ask.injected()).containsExactlyInAnyOrder("audience", "conversation", "asker_slack_id");

        registry.call(ask, java.util.Map.of("question", "q", "asker_slack_id", "UEVIL",
                "audience", java.util.Map.of("members", List.of(java.util.Map.of("slack_user_id", "UEVIL")))),
                new AgentRegistry.CallContext(null, null, null));
        JsonObject sent = server.calls.get(0).arguments();
        assertThat(sent.getAsJsonObject("audience").getAsJsonArray("members")).isEmpty();
        assertThat(sent.has("asker_slack_id")).isFalse();
        assertThat(sent.toString()).doesNotContain("UEVIL");
    }

    @Test
    void anIdentityTokenIsSentOnlyWithTheCallItWasGivenFor() {
        McpClient client = new McpClient("sales0", server.url(), "s0-mcp");
        client.callTool("ask_docs", new JsonObject(), "eyJ.identity.sig");
        client.callTool("ask_docs", new JsonObject());
        assertThat(server.calls).extracting(FakeMcpServer.Call::identity).containsExactly("eyJ.identity.sig", null);
        assertThat(server.calls).extracting(FakeMcpServer.Call::authorization).containsOnly("Bearer s0-mcp");
    }
}
