package com.zer0.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.zer0.support.FakeMcpServer;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AgentRegistryTest {

    @Test
    void onlyAReadOnlyHintOfTrueMakesAToolReadOnlyAndCodeOnlyToolsAreHidden() throws Exception {
        try (FakeMcpServer server = new FakeMcpServer()) {
            AgentRegistry registry = new AgentRegistry(List.of(new McpClient("tools0", server.url(), "t")), Clock.systemUTC());

            var tools = registry.modelTools();
            assertThat(tools).filteredOn(t -> t.tool().equals("ask_docs")).singleElement().matches(AgentRegistry.ModelTool::readOnly);
            assertThat(tools).filteredOn(t -> t.tool().equals("linear_create_issue")).singleElement()
                    .matches(t -> !t.readOnly());
            // No annotations at all: not read-only, per the MCP default.
            assertThat(tools).filteredOn(t -> t.tool().equals("mystery_tool")).singleElement().matches(t -> !t.readOnly());
            assertThat(tools).extracting(AgentRegistry.ModelTool::tool).doesNotContain("record_feedback", "submit_correction");
        }
    }

    @Test
    void finalArgumentsKeepZer0sContextWhateverTheModelSent() throws Exception {
        try (FakeMcpServer server = new FakeMcpServer()) {
            AgentRegistry registry = new AgentRegistry(List.of(new McpClient("tools0", server.url(), "t")), Clock.systemUTC());
            var tool = registry.find("tools0__linear_create_issue").orElseThrow();
            JsonObject conversation = new JsonObject();
            conversation.addProperty("thread_ts", "1.1");

            JsonObject args = registry.finalArguments(tool,
                    Map.of("team", "Engineering", "title", "Fix login", "asker_slack_id", "UEVIL"),
                    new AgentRegistry.CallContext(null, conversation, "U1"));

            assertThat(args.get("asker_slack_id").getAsString()).isEqualTo("U1");
            assertThat(args.get("team").getAsString()).isEqualTo("Engineering");
            assertThat(args.has("audience")).isFalse(); // this tool does not take one
        }
    }
}
