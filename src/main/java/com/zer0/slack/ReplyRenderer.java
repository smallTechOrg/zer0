package com.zer0.slack;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.zer0.agent.Zer0Agent;
import java.util.ArrayList;
import java.util.List;

/** Slack Block Kit for a reply: the text, the sources the agents cited, and feedback buttons. */
public final class ReplyRenderer {

    public static final String FEEDBACK_UP = "zer0_feedback_up";
    public static final String FEEDBACK_DOWN = "zer0_feedback_down";
    public static final String CONFIRM = "zer0_confirm";
    public static final String CANCEL = "zer0_cancel";
    static final int SECTION_LIMIT = 2900;
    static final int MAX_SOURCES = 8;

    private ReplyRenderer() {}

    /** An action waiting for confirmation: its id (the buttons' value) and its summary (escaped mrkdwn). */
    public record Pending(long id, String summary) {}

    /** The blocks for a reply; {@code turnId} goes into the feedback buttons. */
    public static JsonArray render(String text, List<Zer0Agent.Source> sources, long turnId) {
        return render(text, sources, turnId, null, List.of());
    }

    /** As above, with an out-of-date warning under the sources and a Confirm/Cancel block per pending action. */
    public static JsonArray render(String text, List<Zer0Agent.Source> sources, long turnId, String staleWarning,
            List<Pending> pending) {
        JsonArray blocks = new JsonArray();
        for (String chunk : chunks(text, SECTION_LIMIT)) {
            blocks.add(section(chunk));
        }
        if (!sources.isEmpty()) {
            StringBuilder line = new StringBuilder("*Sources:* ");
            int shown = 0;
            for (Zer0Agent.Source s : sources) {
                if (shown == MAX_SOURCES) {
                    line.append(" · and ").append(sources.size() - MAX_SOURCES).append(" more");
                    break;
                }
                if (shown++ > 0) {
                    line.append(" · ");
                }
                String title = escape(s.title());
                line.append(s.url() != null && s.url().startsWith("http") ? "<" + s.url().replace("|", "%7C")
                        .replace(">", "%3E") + "|" + title.replace("|", "¦") + ">" : title);
            }
            blocks.add(context(line.length() > 2900 ? line.substring(0, 2899) + "…" : line.toString()));
        }
        if (staleWarning != null && !staleWarning.isBlank()) {
            String warning = "⚠️ " + escape(staleWarning);
            blocks.add(context(warning.length() > 2900 ? warning.substring(0, 2899) + "…" : warning));
        }
        for (Pending p : pending) {
            JsonObject confirm = new JsonObject();
            confirm.addProperty("type", "actions");
            confirm.addProperty("block_id", "zer0_pending_" + p.id());
            JsonArray choices = new JsonArray();
            JsonObject yes = button("Confirm", CONFIRM, p.id());
            yes.addProperty("style", "primary");
            choices.add(yes);
            choices.add(button("Cancel", CANCEL, p.id()));
            confirm.add("elements", choices);
            blocks.add(section(p.summary().length() > SECTION_LIMIT ? p.summary().substring(0, SECTION_LIMIT - 1) + "…"
                    : p.summary()));
            blocks.add(confirm);
        }
        JsonObject actions = new JsonObject();
        actions.addProperty("type", "actions");
        actions.addProperty("block_id", "zer0_feedback");
        JsonArray buttons = new JsonArray();
        buttons.add(button("👍 Helpful", FEEDBACK_UP, turnId));
        buttons.add(button("👎 Not helpful", FEEDBACK_DOWN, turnId));
        actions.add("elements", buttons);
        blocks.add(actions);
        return blocks;
    }

    /** Slack's control characters made literal, for text that did not come from the model's mrkdwn. */
    public static String escape(String text) {
        return text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static List<String> chunks(String text, int limit) {
        List<String> out = new ArrayList<>();
        String rest = text == null ? "" : text;
        while (rest.length() > limit) {
            int cut = rest.lastIndexOf('\n', limit);
            if (cut < limit / 2) {
                cut = rest.lastIndexOf(' ', limit);
            }
            if (cut < limit / 2) {
                cut = limit;
            }
            out.add(rest.substring(0, cut));
            rest = rest.substring(cut).stripLeading();
        }
        if (!rest.isBlank() || out.isEmpty()) {
            out.add(rest.isBlank() ? " " : rest);
        }
        return out.size() > 40 ? out.subList(0, 40) : out;
    }

    private static JsonObject context(String text) {
        JsonObject context = new JsonObject();
        context.addProperty("type", "context");
        JsonArray elements = new JsonArray();
        elements.add(mrkdwn(text));
        context.add("elements", elements);
        return context;
    }

    private static JsonObject section(String text) {
        JsonObject section = new JsonObject();
        section.addProperty("type", "section");
        section.add("text", mrkdwn(text));
        return section;
    }

    private static JsonObject mrkdwn(String text) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "mrkdwn");
        o.addProperty("text", text);
        return o;
    }

    private static JsonObject button(String label, String actionId, long turnId) {
        JsonObject text = new JsonObject();
        text.addProperty("type", "plain_text");
        text.addProperty("text", label);
        text.addProperty("emoji", true);
        JsonObject button = new JsonObject();
        button.addProperty("type", "button");
        button.add("text", text);
        button.addProperty("action_id", actionId);
        button.addProperty("value", String.valueOf(turnId));
        return button;
    }
}
