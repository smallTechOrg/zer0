package com.zer0.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.zer0.slack.ReplyRenderer;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** A short, human line for an action waiting for confirmation, built from the tool name and its arguments. */
final class ProposalSummary {

    private static final Map<String, String> KNOWN = Map.ofEntries(
            Map.entry("linear_create_issue", "Create Linear issue"),
            Map.entry("trello_create_card", "Create Trello card"),
            Map.entry("drive_create_file", "Create Drive file"),
            Map.entry("drive_copy_file", "Copy Drive file"),
            Map.entry("drive_move_file", "Move Drive file"),
            Map.entry("comment_google_doc", "Comment on Google Doc"),
            Map.entry("linear_update_issue", "Update Linear issue"),
            Map.entry("linear_comment", "Comment on Linear issue"),
            Map.entry("trello_update_card", "Update Trello card"),
            Map.entry("trello_comment", "Comment on Trello card"),
            Map.entry("github_comment", "Comment on GitHub"),
            Map.entry("github_create_issue", "Create GitHub issue"),
            // code0's four writes (SMA-251)
            Map.entry("start_build", "Start a code0 build"),
            Map.entry("start_repo_change", "Change a repo with code0"),
            Map.entry("approve_repo_change", "Approve code0's plan"),
            Map.entry("publish_repo_change", "Open code0's pull request"));
    /** drive_create_file's {@code kind} → headline. */
    private static final Map<String, String> CREATE_KIND = Map.of(
            "doc", "Create Google Doc",
            "sheet", "Create Google Sheet",
            "slides", "Create Google Slides",
            "folder", "Create Drive folder");
    /** Tools that comment: their text is what the line quotes. */
    private static final Set<String> COMMENTS = Set.of("comment_google_doc", "linear_comment", "trello_comment",
            "github_comment");
    /** Tools that change an existing issue or card. */
    private static final Set<String> UPDATES = Set.of("linear_update_issue", "trello_update_card");
    /** code0's writes: the request or idea is the quoted title. */
    private static final Set<String> CODE0 = Set.of("start_build", "start_repo_change", "approve_repo_change",
            "publish_repo_change");
    private static final int MAX_VALUE = 120;

    private ProposalSummary() {}

    /** Slack mrkdwn that is safe to show: every value from the arguments is escaped. */
    static String of(String tool, JsonObject args) {
        StringBuilder out = new StringBuilder("*").append(ReplyRenderer.escape(headline(tool, args))).append('*');
        String target = tool.equals("github_comment") ? first(args, "url") : first(args, "issue", "card");
        if (target != null && (COMMENTS.contains(tool) || UPDATES.contains(tool))) {
            // "*Update Linear issue* SMA-12: state=Done", "*Comment on Trello card* abc: “called”"
            out.append(' ').append(ReplyRenderer.escape(target));
            String text = first(args, "text", "body");
            if (text != null) {
                out.append(": “").append(ReplyRenderer.escape(text)).append('”');
            } else {
                appendRest(out, args, Set.of("issue", "card"));
            }
            return out.toString();
        }
        if (COMMENTS.contains(tool)) {
            String text = first(args, "text", "body");
            if (text != null) {
                return out.append(": “").append(ReplyRenderer.escape(text)).append('”').toString();
            }
        }
        if (tool.startsWith("drive_") && first(args, "name") == null && first(args, "file_id") != null) {
            // Drive takes ids: "*Move Drive file*: file 1AbC to folder F9"
            out.append(": file ").append(ReplyRenderer.escape(first(args, "file_id")));
            if (tool.equals("drive_move_file") && first(args, "folder_id") != null) {
                out.append(" to folder ").append(ReplyRenderer.escape(first(args, "folder_id")));
            }
            return out.toString();
        }
        if (CODE0.contains(tool)) {
            return code0(tool, args, out);
        }
        String title = first(args, "title", "name", "summary");
        String where = first(args, "team", "board", "project", "list", "repo");
        String list = args.has("board") ? first(args, "list") : null;
        if (where != null) {
            out.append(" in ").append(ReplyRenderer.escape(where));
            if (list != null && !list.equals(where)) {
                out.append(" / ").append(ReplyRenderer.escape(list));
            }
        }
        if (title != null) {
            out.append(": “").append(ReplyRenderer.escape(title)).append('”');
        } else if (where == null) {
            appendRest(out, args, Set.of());
        }
        return out.toString();
    }

    /**
     * code0's writes: "*Change a repo with code0* in acme-org/greeter: “Change the heading”", "*Approve code0's plan*:
     * change b_aaaaaaaaaa, plan version 2". Nothing is added that the arguments do not hold.
     */
    private static String code0(String tool, JsonObject args, StringBuilder out) {
        String repo = first(args, "repo");
        if (repo != null) {
            out.append(" in ").append(ReplyRenderer.escape(repo));
        }
        String quoted = first(args, "request", "idea");
        if (quoted != null) {
            out.append(": “").append(ReplyRenderer.escape(quoted)).append('”');
        }
        if (tool.equals("approve_repo_change") || tool.equals("publish_repo_change")) {
            String change = first(args, "change_id");
            if (change != null) {
                out.append(": change ").append(ReplyRenderer.escape(change));
                String version = tool.equals("approve_repo_change") ? first(args, "plan_version") : null;
                if (version != null) {
                    out.append(", plan version ").append(ReplyRenderer.escape(version));
                }
            }
        }
        return out.toString();
    }

    /**
     * What a small write did, as plain text (not escaped: the renderer escapes it), for the "Done:" line, e.g.
     * "SMA-12", "commented on Plan v2", "updated Call Acme". {@code structured} is the tool's result (null when it
     * failed or had none); the arguments name the target when the result does not.
     */
    static String doneLabel(String tool, JsonObject args, JsonObject structured) {
        String name = structured == null ? null : first(structured, "identifier", "title", "name");
        if (name == null && args != null) {
            name = first(args, "issue", "card", "title", "name");
        }
        if (COMMENTS.contains(tool)) {
            return name == null ? "commented" : "commented on " + name;
        }
        if (UPDATES.contains(tool)) {
            return name == null ? "updated" : "updated " + name;
        }
        return name != null ? name : headline(tool, args == null ? new JsonObject() : args);
    }

    private static void appendRest(StringBuilder out, JsonObject args, Set<String> skip) {
        boolean first = true;
        for (var e : args.entrySet()) {
            if (e.getValue().isJsonPrimitive() && !isInjected(e.getKey()) && !skip.contains(e.getKey())) {
                out.append(first ? ": " : ", ").append(ReplyRenderer.escape(e.getKey())).append('=')
                        .append(ReplyRenderer.escape(clip(e.getValue().getAsString())));
                first = false;
            }
        }
    }

    private static boolean isInjected(String key) {
        return com.zer0.mcp.AgentRegistry.INJECTED.contains(key);
    }

    private static String headline(String tool, JsonObject args) {
        if (tool.equals("drive_create_file")) {
            String kind = first(args, "kind");
            String byKind = kind == null ? null : CREATE_KIND.get(kind.toLowerCase(Locale.ROOT));
            if (byKind != null) {
                return byKind;
            }
        }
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
