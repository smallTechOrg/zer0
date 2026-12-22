package com.zer0.web;

import com.zer0.config.Zer0Properties;
import com.zer0.mcp.AgentRegistry;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET /health (spec/agent-standard.md section 4): {@code {"status":"ok","version":...}} when the database answers,
 * else {@code status "error"} with HTTP 503. With {@code ?detail=1} also the model, Slack and every agent (calls each
 * agent's tools/list, so it is not for probes). Never shows a secret.
 */
@RestController
public class HealthController {

    private final JdbcClient jdbc;
    private final Zer0Properties props;
    private final AgentRegistry agents;

    private final String version;

    public HealthController(JdbcClient jdbc, Zer0Properties props, AgentRegistry agents,
            @org.springframework.beans.factory.annotation.Value("${ZER0_VERSION:dev}") String version) {
        this.version = version == null || version.isBlank() ? "dev" : version.strip();
        this.jdbc = jdbc;
        this.props = props;
        this.agents = agents;
    }

    @GetMapping("/health")
    public org.springframework.http.ResponseEntity<Map<String, Object>> health(@org.springframework.web.bind.annotation.RequestParam(name = "detail",
            defaultValue = "0") String detail) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean db;
        try {
            db = jdbc.sql("SELECT 1").query(Integer.class).single() == 1;
        } catch (RuntimeException e) {
            db = false;
        }
        out.put("status", db ? "ok" : "error");
        out.put("version", version);
        org.springframework.http.HttpStatus code = db ? org.springframework.http.HttpStatus.OK
                : org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
        if (!"1".equals(detail)) {
            return org.springframework.http.ResponseEntity.status(code).body(out);
        }
        Map<String, Object> components = new LinkedHashMap<>();
        components.put("Database", db ? "UP" : "DOWN");
        components.put("Model", props.model().configured()
                ? "UP: " + props.model().activeModel() + (props.model().openAiCompatible() ? " (OpenAI-compatible)" : "")
                : "OFF: no model configured");
        components.put("Slack", props.slack().configured() ? "UP: configured" : "OFF: bot token or signing secret missing");
        for (AgentRegistry.ServerStatus s : agents.status()) {
            components.put("Agent " + s.name(), (s.up() ? "UP: " : "DOWN: ") + s.detail());
        }
        out.put("components", components);
        return org.springframework.http.ResponseEntity.status(code).body(out);
    }
}
