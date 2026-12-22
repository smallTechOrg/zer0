package com.zer0.agent;

import com.zer0.agent.LlmClient.LlmTurn;
import com.zer0.agent.LlmClient.ToolCall;
import com.zer0.agent.LlmClient.ToolSpec;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The judgement for messages the addressing rules cannot settle (spec/agent.md › "Is a message for Zer0?"): one cheap
 * model call, {@code classify_message}, on the configured model. The tool is asked for, not forced (Claude 5.5 models
 * reject a forced tool_choice). Never throws: a failure or no answer gives the default, silent, or eyes when Zer0 was
 * mentioned. A mention is never silent; an unmentioned message is never eyes.
 */
@Service
public class AddressClassifier {

    private static final Logger log = LoggerFactory.getLogger(AddressClassifier.class);
    static final int MAX_THREAD_LINES = 8;
    static final int MAX_LINE_CHARS = 600;
    static final int MAX_MESSAGE_CHARS = 2000;
    private static final Set<String> ACTIONS = Set.of("reply", "silent", "eyes");

    static final ToolSpec TOOL = new ToolSpec("classify_message",
            "Report whether Zer0 should reply to the new message, stay silent, or only react with 👀.",
            Map.of("action", Map.of("type", "string", "enum", List.of("reply", "silent", "eyes"), "description",
                            "reply: the message asks Zer0 something or continues that person's conversation with Zer0. "
                                    + "silent: it is not for Zer0. eyes: Zer0 was tagged but nothing is asked of it."),
                    "reason", Map.of("type", "string", "description", "one short sentence")),
            List.of("action", "reason"), true);

    static final String SYSTEM = """
            You decide whether Zer0, an AI assistant in a team's Slack, should answer a message. Zer0 is also called \
            zer0, docs0 or zero; its own messages appear as "Zer0: ...". People in a thread talk to each other far \
            more than to Zer0, and Zer0 must not interrupt them.

            Answer with action:
            - reply: only when the new message asks Zer0 something or asks it to do something, or clearly continues \
            that same person's own conversation with Zer0 (a follow-up question or request to Zer0 about what Zer0 \
            just answered them, e.g. "and for annual plans?" or "what about annual plans then" right after Zer0 \
            answered that person).
            - silent: messages between people (talking to or about a teammate, updates, plans, "I've updated the \
            proposal"), thanks to anyone (including Zer0), praise, opinions, reactions and acknowledgements ("This \
            too. Not bad I would say", "nice", "ok"), and anything not addressed to Zer0. A message that names or \
            tags another person is for that person.
            - eyes: only when Zer0 was @mentioned but nothing is asked of Zer0 (it is tagged so it sees something).

            When unsure: silent, or eyes if Zer0 was @mentioned. If Zer0 was @mentioned, never answer silent.
            Always answer by calling classify_message exactly once; do not reply with text.""";

    /** {@code action} is reply, silent or eyes. Tokens are what the judgement cost (0 when the call failed). */
    public record Verdict(String action, String reason, long inputTokens, long outputTokens) {}

    private final LlmClient llm;

    public AddressClassifier(LlmClient llm) {
        this.llm = llm;
    }

    /**
     * @param threadLines the thread's last messages as "Name: text", oldest first (only the last 8 are used)
     * @param authorName who wrote the new message
     * @param message the new message
     * @param mentioned whether Zer0 was @mentioned in it
     */
    public Verdict judge(List<String> threadLines, String authorName, String message, boolean mentioned) {
        String fallback = mentioned ? "eyes" : "silent";
        String user;
        try {
            user = userText(threadLines, authorName, message, mentioned);
        } catch (RuntimeException e) {
            log.warn("Address judgement input failed: {}", e.toString());
            return new Verdict(fallback, "no judgement: bad input", 0, 0);
        }
        LlmTurn turn;
        try {
            turn = llm.oneShot(SYSTEM, user, TOOL);
        } catch (RuntimeException e) {
            log.warn("Address judgement failed: {}", e.toString());
            return new Verdict(fallback, "no judgement: the check failed", 0, 0);
        }
        if (turn == null) {
            return new Verdict(fallback, "no judgement: no answer", 0, 0);
        }
        List<ToolCall> calls = turn.toolCalls() == null ? List.of() : turn.toolCalls();
        for (ToolCall call : calls) {
            if (TOOL.name().equals(call.name()) && call.input() != null
                    && call.input().get("action") instanceof String a
                    && ACTIONS.contains(a.strip().toLowerCase(java.util.Locale.ROOT))) {
                String action = a.strip().toLowerCase(java.util.Locale.ROOT);
                // Tagged: never silent. Not tagged: there is nothing to react to, so eyes means silent.
                if (mentioned && action.equals("silent")) {
                    action = "eyes";
                } else if (!mentioned && action.equals("eyes")) {
                    action = "silent";
                }
                String reason = call.input().get("reason") instanceof String r ? r.strip() : "";
                return new Verdict(action, reason, turn.inputTokens(), turn.outputTokens());
            }
        }
        return new Verdict(fallback, "no judgement: no classify_message call", turn.inputTokens(),
                turn.outputTokens());
    }

    static String userText(List<String> threadLines, String authorName, String message, boolean mentioned) {
        StringBuilder text = new StringBuilder();
        List<String> lines = threadLines == null ? List.of()
                : threadLines.subList(Math.max(0, threadLines.size() - MAX_THREAD_LINES), threadLines.size());
        if (lines.isEmpty()) {
            text.append("This is a new message, not in a thread.\n\n");
        } else {
            text.append("The thread so far, oldest first:\n");
            for (String line : lines) {
                text.append(clip(line, MAX_LINE_CHARS)).append('\n');
            }
            text.append('\n');
        }
        String author = authorName == null || authorName.isBlank() ? "Someone" : authorName.strip();
        text.append("Zer0 was ").append(mentioned ? "" : "not ").append("@mentioned in the new message.\n");
        text.append("New message from ").append(author).append(":\n")
                .append(clip(message == null ? "" : message, MAX_MESSAGE_CHARS));
        return text.toString();
    }

    private static String clip(String s, int max) {
        String t = s == null ? "" : s.strip();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
