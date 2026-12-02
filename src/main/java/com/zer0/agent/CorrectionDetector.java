package com.zer0.agent;

import com.zer0.agent.LlmClient.LlmTurn;
import com.zer0.agent.LlmClient.ToolCall;
import com.zer0.agent.LlmClient.ToolSpec;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Decides, with one cheap model call, whether a follow-up corrects Zer0's previous answer. The model is asked to call
 * {@code classify_reply} but not forced to (Claude Sonnet/Opus 5.5 reject a forced tool_choice); no call means "not a
 * correction".
 */
@Service
public class CorrectionDetector {

    private static final Logger log = LoggerFactory.getLogger(CorrectionDetector.class);
    static final ToolSpec TOOL = new ToolSpec("classify_reply",
            "Report whether the new message corrects the previous answer.",
            Map.of("is_correction", Map.of("type", "boolean", "description",
                            "true only if the person says the previous answer was wrong or out of date and gives the right information"),
                    "correction", Map.of("type", "string", "description",
                            "the corrected information as a short standalone statement; empty when is_correction is false")),
            List.of("is_correction", "correction"), true);
    static final String SYSTEM = """
            You check one Slack message in a thread with an assistant. Decide if the new message tells the assistant \
            that its previous answer was wrong or out of date AND states what is right (for example "that's wrong, \
            it's 30 days now"). A new question, a follow-up, thanks, or a complaint without the right information is \
            not a correction. If it is one, write the corrected information as a short standalone statement. Always \
            answer by calling classify_reply exactly once, also when the message is not a correction; do not reply \
            with text.""";

    /** {@code correction} is null when the message is not a correction. Tokens are what the check cost. */
    public record Result(String correction, long inputTokens, long outputTokens) {}

    private final LlmClient llm;

    public CorrectionDetector(LlmClient llm) {
        this.llm = llm;
    }

    /** The verdict, or null when the check itself failed (treat as "not a correction"). */
    public Result check(String previousQuestion, String previousReply, String message) {
        String user = "Previous question: " + previousQuestion + "\nPrevious answer: " + previousReply
                + "\n\nNew message: " + message;
        try {
            LlmTurn turn = llm.oneShot(SYSTEM, user, TOOL);
            for (ToolCall call : turn.toolCalls()) {
                if (TOOL.name().equals(call.name()) && call.input() != null
                        && Boolean.TRUE.equals(call.input().get("is_correction"))
                        && call.input().get("correction") instanceof String c && !c.isBlank()) {
                    return new Result(c.strip(), turn.inputTokens(), turn.outputTokens());
                }
            }
            return new Result(null, turn.inputTokens(), turn.outputTokens());
        } catch (RuntimeException e) {
            log.warn("Correction check failed: {}", e.toString());
            return null;
        }
    }
}
