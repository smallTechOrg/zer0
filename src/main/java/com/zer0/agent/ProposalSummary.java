package com.zer0.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.zer0.slack.ReplyRenderer;
import java.util.Locale;
import java.util.Map;

/** A short, human line for an action waiting for confirmation, built from the tool name and its arguments. */
final class ProposalSummary {

    private static final Map<String, String> KNOWN = Map.of(
            "linear_create_issue", "Create Linear issue",
            "trello_create_card", "Create Trello card");
    private static final int MAX_VALUE = 120;

    private ProposalSummary() {}

    /** Slack mrkdwn that is safe to show: every value from the arguments is escaped. */
    static String of(String tool, JsonObject args) {
        String title = first(args, "title", "name", "summary");
        String where = first(args, "team", "board", "project", "list");
        String list = args.has("board") ? first(args, "list") : null;
        StringBuilder out = new StringBuilder("*").append(ReplyRenderer.escape(headline(tool))).append('*');
        if (where != null) {
            out.append(" in ").append(ReplyRenderer.escape(where));
            if (list != null && !list.equals(where)) {
                out.append(" / ").append(ReplyRenderer.escape(list));
            }
        }
        if (title != null) {
            out.append(": “").append(ReplyRenderer.escape(title)).append('”');
        } else if (where == null) {
            for (var e : args.entrySet()) {
                if (e.getValue().isJsonPrimitive() && !isInjected(e.getKey())) {
                    out.append(out.indexOf(":") < 0 ? ": " : ", ").append(ReplyRenderer.escape(e.getKey())).append('=')
                            .append(ReplyRenderer.escape(clip(e.getValue().getAsString())));
                }
            }
        }
        return out.toString();
    }

    private static boolean isInjected(String key) {
        return com.zer0.mcp.AgentRegistry.INJECTED.contains(key);
    }

    private static String headline(String tool) {
        String known = KNOWN.get(tool);
        if (known != null) {
            return known;
        }
        String words = tool.replace('_', ' ').strip().toLowerCase(Locale.ROOT);
        return words.isEmpty() ? tool : Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }

    private static String first(JsonObject args, String... keys) {
        for (String key : keys) {
            JsonElement e = args.get(key);
            if (e != null && e.isJsonPrimitive() && !e.getAsString().isBlank()) {
                return clip(e.getAsString().strip());
            }
        }
        return null;
    }

    private static String clip(String s) {
        return s.length() <= MAX_VALUE ? s : s.substring(0, MAX_VALUE - 1) + "…";
    }
}
