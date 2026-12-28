package com.zer0.slack;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.zer0.agent.Zer0Agent;
import java.util.ArrayList;
import java.util.List;

/**
 * Slack Block Kit for a reply: the text, what Zer0 already did ("Done:"), the sources the agents cited, one Confirm all /
 * Cancel pair for the answer's batch of proposed actions, and feedback buttons. Also the card updates after a press:
 * the batch's buttons give way to its progress ("Copying 2/3…") and then to one ✅/❌ line per action.
 */
public final class ReplyRenderer {

    public static final String FEEDBACK_UP = "zer0_feedback_up";
    public static final String FEEDBACK_DOWN = "zer0_feedback_down";
    /** The batch's buttons (Phase 7): their value is the turn id. */
    public static final String CONFIRM_ALL = "zer0_confirm_all";
    public static final String CANCEL_ALL = "zer0_cancel_all";
    /** One action's buttons on cards from before Phase 7: their value is the pending_call id. */
    public static final String CONFIRM = "zer0_confirm";
    public static final String CANCEL = "zer0_cancel";
    /** Block ids: every block of the batch starts with {@link #BATCH}; a card from before Phase 7 has these per action. */
    static final String BATCH = "zer0_batch";
    static final String BATCH_ACTIONS = "zer0_batch_actions";
    static final String BATCH_STATE = "zer0_batch_state";
    static final String PENDING_PREFIX = "zer0_pending_";
    static final String DONE_BLOCK = "zer0_done";
    static final String FEEDBACK_BLOCK = "zer0_feedback";
    static final int SECTION_LIMIT = 2900;
    static final int MAX_SOURCES = 8;
    /** Slack's limit on blocks in one message. */
    static final int MAX_BLOCKS = 50;

    private ReplyRenderer() {}

    /** An action waiting for confirmation: its id and its summary (escaped mrkdwn). */
    public record Pending(long id, String summary) {}

    /** The blocks for a reply; {@code turnId} goes into the feedback buttons. */
    public static JsonArray render(String text, List<Zer0Agent.Source> sources, long turnId) {
        return render(text, sources, turnId, null, List.of(), List.of());
    }

    /** As below, with nothing done directly. */
    public static JsonArray render(String text, List<Zer0Agent.Source> sources, long turnId, String staleWarning,
            List<Pending> pending) {
        return render(text, sources, turnId, staleWarning, pending, List.of());
    }

    /**
     * The blocks for a reply: the text, the "Done:" line for the small writes Zer0 ran directly, the sources, an
     * out-of-date warning, the batch of actions waiting for one Confirm (buttons valued with {@code turnId}), and the
     * feedback buttons.
     */
    public static JsonArray render(String text, List<Zer0Agent.Source> sources, long turnId, String staleWarning,
            List<Pending> pending, List<Zer0Agent.Done> done) {
        JsonArray blocks = new JsonArray();
        for (String chunk : chunks(text, SECTION_LIMIT)) {
            blocks.add(section(chunk));
        }
        String doneLines = doneLines(done == null ? List.of() : done);
        if (!doneLines.isEmpty()) {
            List<String> parts = chunks(doneLines, SECTION_LIMIT);
            for (int i = 0; i < parts.size(); i++) {
                blocks.add(withId(section(parts.get(i)), i == 0 ? DONE_BLOCK : DONE_BLOCK + "_" + (i + 1)));
            }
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
                line.append(link(s.url(), s.title()));
            }
            blocks.add(context(line.length() > 2900 ? line.substring(0, 2899) + "…" : line.toString()));
        }
        if (staleWarning != null && !staleWarning.isBlank()) {
            String warning = "⚠️ " + escape(staleWarning);
            blocks.add(context(warning.length() > 2900 ? warning.substring(0, 2899) + "…" : warning));
        }
        if (pending != null && !pending.isEmpty()) {
            StringBuilder items = new StringBuilder();
            for (int i = 0; i < pending.size(); i++) {
                String summary = oneLine(pending.get(i).summary(), 600);
                items.append(i > 0 ? "\n" : "").append(pending.size() > 1 ? (i + 1) + ". " : "").append(summary);
            }
            List<String> parts = chunks(items.toString(), SECTION_LIMIT);
            for (int i = 0; i < parts.size(); i++) {
                blocks.add(withId(section(parts.get(i)), BATCH + "_items" + (i == 0 ? "" : "_" + (i + 1))));
            }
            JsonObject confirm = new JsonObject();
            confirm.addProperty("type", "actions");
            confirm.addProperty("block_id", BATCH_ACTIONS);
            JsonArray choices = new JsonArray();
            JsonObject yes = button(pending.size() == 1 ? "Confirm" : "Confirm all (" + pending.size() + ")",
                    CONFIRM_ALL, turnId);
            yes.addProperty("style", "primary");
            choices.add(yes);
            choices.add(button("Cancel", CANCEL_ALL, turnId));
            confirm.add("elements", choices);
            blocks.add(confirm);
        }
        JsonObject actions = new JsonObject();
        actions.addProperty("type", "actions");
        actions.addProperty("block_id", FEEDBACK_BLOCK);
        JsonArray buttons = new JsonArray();
        buttons.add(button("👍 Helpful", FEEDBACK_UP, turnId));
        buttons.add(button("👎 Not helpful", FEEDBACK_DOWN, turnId));
        actions.add("elements", buttons);
        blocks.add(actions);
        return blocks;
    }

    /**
     * "Done: <link>, <link>" for the small writes that worked, then one "❌ Couldn't …" line per one that failed. Empty
     * when nothing was done.
     */
    static String doneLines(List<Zer0Agent.Done> done) {
        List<String> ok = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (Zer0Agent.Done d : done) {
            String label = d.label() != null && !d.label().isBlank() ? d.label() : d.tool() == null ? "the action"
                    : d.tool().replace('_', ' ');
            if (d.error() == null || d.error().isBlank()) {
                ok.add(link(d.url(), oneLine(label, 200)));
            } else {
                failed.add("❌ Couldn't " + escape(oneLine(label, 200)) + ": " + escape(oneLine(d.error(), 300)));
            }
        }
        StringBuilder out = new StringBuilder();
        if (!ok.isEmpty()) {
            out.append("Done: ").append(String.join(", ", ok)).append('.');
        }
        for (String f : failed) {
            out.append(out.isEmpty() ? "" : "\n").append(f);
        }
        return out.toString();
    }

    /**
     * The card after a press on the batch's buttons: the batch's blocks (summary list, buttons, an earlier state)
     * replaced, in place, by {@code state} (mrkdwn: progress, or one ✅/❌ line per action and who pressed). The rest
     * of the message (answer, sources, feedback) stays as it was.
     */
    /**
     * A notification message after its action button was used: that button removed (the link buttons stay) and a
     * context line {@code line} (Slack mrkdwn Zer0 built, with the mention) added.
     */
    public static JsonArray withoutNotifyButton(JsonArray blocks, String line) {
        JsonArray out = new JsonArray();
        for (var element : blocks) {
            if (element instanceof JsonObject block && block.get("elements") instanceof JsonArray elements
                    && "actions".equals(block.has("type") ? block.get("type").getAsString() : null)) {
                JsonArray kept = new JsonArray();
                for (var e : elements) {
                    if (!(e instanceof JsonObject b && b.has("action_id")
                            && AgentNotifier.ACT_ACTION.equals(b.get("action_id").getAsString()))) {
                        kept.add(e);
                    }
                }
                if (kept.isEmpty()) {
                    continue;
                }
                JsonObject copy = block.deepCopy();
                copy.add("elements", kept);
                out.add(copy);
            } else {
                out.add(element);
            }
        }
        JsonObject context = new JsonObject();
        context.addProperty("type", "context");
        JsonArray elements = new JsonArray();
        JsonObject text = new JsonObject();
        text.addProperty("type", "mrkdwn");
        text.addProperty("text", "✅ " + line);
        elements.add(text);
        context.add("elements", elements);
        out.add(context);
        return out;
    }

    public static JsonArray batchState(JsonArray blocks, String state) {
        return replace(blocks, id -> id.startsWith(BATCH), false, BATCH_STATE, state);
    }

    /**
     * The card after a press on one action's buttons of a card from before Phase 7: that action's buttons and the
     * summary above them replaced by {@code state}. Other actions keep their buttons.
     */
    public static JsonArray pendingState(JsonArray blocks, long pendingId, String state) {
        String id = PENDING_PREFIX + pendingId;
        return replace(blocks, id::equals, true, "zer0_result_" + pendingId, state);
    }

    private static JsonArray replace(JsonArray blocks, java.util.function.Predicate<String> remove,
            boolean withSectionAbove, String stateId, String state) {
        JsonArray out = new JsonArray();
        int at = -1;
        for (var element : blocks) {
            if (!(element instanceof JsonObject block)) {
                continue;
            }
            String id = block.has("block_id") && block.get("block_id").isJsonPrimitive()
                    ? block.get("block_id").getAsString() : "";
            boolean oldState = id.equals(stateId) || id.startsWith(stateId + "_");
            if (remove.test(id) || oldState) {
                if (withSectionAbove && !oldState && !out.isEmpty()
                        && out.get(out.size() - 1) instanceof JsonObject above
                        && "section".equals(above.has("type") ? above.get("type").getAsString() : null)) {
                    out.remove(out.size() - 1);
                }
                if (at < 0) {
                    at = out.size();
                }
                continue;
            }
            if (at < 0 && FEEDBACK_BLOCK.equals(id)) {
                at = out.size();
            }
            out.add(block);
        }
        if (at < 0) {
            at = out.size();
        }
        List<String> parts = chunks(state, SECTION_LIMIT);
        JsonArray result = new JsonArray();
        for (int i = 0; i < out.size(); i++) {
            if (i == at) {
                addState(result, parts, stateId);
            }
            result.add(out.get(i));
        }
        if (at == out.size()) {
            addState(result, parts, stateId);
        }
        while (result.size() > MAX_BLOCKS) {
            result.remove(0); // the answer's first section goes first: the state and buttons matter more here
        }
        return result;
    }

    private static void addState(JsonArray result, List<String> parts, String stateId) {
        for (int i = 0; i < parts.size(); i++) {
            result.add(withId(section(parts.get(i)), i == 0 ? stateId : stateId + "_" + (i + 1)));
        }
    }

    /** A link in mrkdwn that cannot break out ({@code url} must be http(s)); else the escaped label alone. */
    static String link(String url, String label) {
        String title = escape(label == null ? "" : label);
        return url != null && url.startsWith("http") ? "<" + url.replace("|", "%7C").replace(">", "%3E") + "|"
                + title.replace("|", "¦") + ">" : title;
    }

    private static String oneLine(String text, int max) {
        String s = text == null ? "" : text.replaceAll("\\s*\\n\\s*", " ").strip();
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static JsonObject withId(JsonObject block, String id) {
        block.addProperty("block_id", id);
        return block;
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
