package com.zer0.agent;

import java.util.List;
import java.util.Map;

/**
 * The network edge to the language model: Anthropic or an OpenAI-compatible endpoint (copied from tools0);
 * tests substitute a scripted fake. Nothing outside the implementation sees SDK types.
 */
public interface LlmClient {

    /** Starts one conversation with a fixed system prompt and tool set. Makes no network call. */
    LlmSession start(String systemPrompt, List<ToolSpec> tools);

    /**
     * One small model call outside any conversation: a system prompt, one user message and one
     * tool the model is asked to call. Cheap settings (low effort, short output). The call is not
     * forced (Claude Sonnet/Opus 5.5 reject a forced tool_choice), so the turn may carry no tool
     * call; callers treat that as their default answer. Throws {@link LlmException} when the call fails.
     */
    LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool);

    /**
     * {@link #oneShot(String, String, ToolSpec)} on the named model. Clients that cannot switch models ignore
     * {@code model} and use their own (the default).
     */
    default LlmTurn oneShot(String model, String systemPrompt, String userText, ToolSpec tool) {
        return oneShot(systemPrompt, userText, tool);
    }

    /**
     * Cost in USD of these tokens at the active provider's prices, or null when this client does not know (callers
     * then fall back to the Anthropic prices from the environment).
     */
    default java.math.BigDecimal costOf(long inputTokens, long outputTokens) {
        return null;
    }

    /** The active model's name for status pages, or null when this client does not know. */
    default String activeModel() {
        return null;
    }

    /** Whether a model is configured, or null when this client does not know. */
    default Boolean ready() {
        return null;
    }

    /** One conversation. The session keeps the message history; each call is one model turn. */
    interface LlmSession {

        /** Sends a plain user message and returns the model's turn. */
        LlmTurn send(String userText);

        /**
         * Sends the results of every tool call from the previous turn in one user message.
         * {@code note}, when not null, is appended as text after the results.
         */
        LlmTurn sendToolResults(List<ToolResult> results, String note);

        /**
         * Makes every later call of this session use {@code model} (the history is kept). Clients that cannot
         * switch models ignore it.
         */
        default void useModel(String model) {}
    }

    /**
     * A tool the model may call. {@code properties} is the JSON Schema "properties" object
     * as plain maps. A strict tool must list every property in {@code required}.
     */
    record ToolSpec(
            String name, String description, Map<String, Object> properties, List<String> required, boolean strict) {}

    /** A tool call from the model. {@code input} is the parsed JSON object, or null if it was not an object. */
    record ToolCall(String id, String name, Map<String, Object> input) {}

    record ToolResult(String toolUseId, String content, boolean isError) {}

    enum StopReason { TOOL_USE, END_TURN, MAX_TOKENS, REFUSAL, OTHER }

    /**
     * One model turn. Token counts are for this turn only; input tokens include cache reads
     * and cache writes. {@code stopDetail} is the raw stop reason or refusal category, for logs. {@code costUsd} is this turn's cost at the price of the model that produced it, or null
     * when the client does not know (callers then use the configured prices).
     */
    record LlmTurn(
            StopReason stopReason,
            String text,
            List<ToolCall> toolCalls,
            long inputTokens,
            long outputTokens,
            String stopDetail,
            java.math.BigDecimal costUsd) {

        /** A turn whose cost is not known. */
        public LlmTurn(StopReason stopReason, String text, List<ToolCall> toolCalls, long inputTokens,
                long outputTokens, String stopDetail) {
            this(stopReason, text, toolCalls, inputTokens, outputTokens, stopDetail, null);
        }

        /** This turn with its cost set. */
        public LlmTurn withCost(java.math.BigDecimal cost) {
            return new LlmTurn(stopReason, text, toolCalls, inputTokens, outputTokens, stopDetail, cost);
        }
    }

    /** A failed model call. {@code type} names the failure, e.g. "RateLimitException (rate_limit_error, HTTP 429)". */
    class LlmException extends RuntimeException {

        private final String type;

        public LlmException(String type, String message, Throwable cause) {
            super(message, cause);
            this.type = type;
        }

        public String type() {
            return type;
        }
    }
}
