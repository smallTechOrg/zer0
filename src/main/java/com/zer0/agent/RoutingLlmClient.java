package com.zer0.agent;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.Supplier;

/**
 * Picks the model of each call at runtime (spec/agent.md › "Decided: runtime model choice"). A session starts on the
 * default model; once {@code escalateAfterRounds} rounds of tool results have been sent it uses the reasoning model
 * for the rest (unless that is "none"). {@code oneShot} (judgements, correction checks) always uses the default
 * model. Every turn carries its cost at the price of the model that produced it. The settings are read once per
 * session, so one answer never mixes two configurations.
 */
public class RoutingLlmClient implements LlmClient {

    private final LlmClient delegate;
    private final Supplier<ModelSettings.Snapshot> settings;

    public RoutingLlmClient(LlmClient delegate, Supplier<ModelSettings.Snapshot> settings) {
        this.delegate = delegate;
        this.settings = settings;
    }

    /** The client that makes the calls. */
    public LlmClient delegate() {
        return delegate;
    }

    @Override
    public LlmSession start(String systemPrompt, List<ToolSpec> tools) {
        return new Routed(delegate.start(systemPrompt, tools), settings.get());
    }

    @Override
    public LlmTurn oneShot(String systemPrompt, String userText, ToolSpec tool) {
        ModelSettings.Snapshot s = settings.get();
        return oneShot(s, s.defaultModel(), systemPrompt, userText, tool);
    }

    @Override
    public LlmTurn oneShot(String model, String systemPrompt, String userText, ToolSpec tool) {
        ModelSettings.Snapshot s = settings.get();
        return oneShot(s, model == null || model.isBlank() ? s.defaultModel() : model, systemPrompt, userText, tool);
    }

    private LlmTurn oneShot(ModelSettings.Snapshot s, String model, String systemPrompt, String userText,
            ToolSpec tool) {
        return priced(delegate.oneShot(model, systemPrompt, userText, tool), s, model);
    }

    /** The cost at the default model's price. */
    @Override
    public BigDecimal costOf(long inputTokens, long outputTokens) {
        ModelSettings.Snapshot s = settings.get();
        return s.cost(s.defaultModel(), inputTokens, outputTokens);
    }

    @Override
    public String activeModel() {
        return settings.get().defaultModel();
    }

    @Override
    public Boolean ready() {
        return delegate.ready();
    }

    /** The turn with its cost on {@code model}; a turn that already knows its cost is kept as it is. */
    private static LlmTurn priced(LlmTurn turn, ModelSettings.Snapshot s, String model) {
        if (turn == null || turn.costUsd() != null) {
            return turn;
        }
        BigDecimal cost = s.cost(model, turn.inputTokens(), turn.outputTokens());
        return cost == null ? turn : turn.withCost(cost);
    }

    private static final class Routed implements LlmSession {

        private final LlmSession inner;
        private final ModelSettings.Snapshot settings;
        private int toolRounds;
        private String model;
        private boolean pinned;

        Routed(LlmSession inner, ModelSettings.Snapshot settings) {
            this.inner = inner;
            this.settings = settings;
        }

        @Override
        public synchronized LlmTurn send(String userText) {
            String m = route();
            return priced(inner.send(userText), settings, m);
        }

        @Override
        public synchronized LlmTurn sendToolResults(List<ToolResult> results, String note) {
            toolRounds++;
            String m = route();
            return priced(inner.sendToolResults(results, note), settings, m);
        }

        /** A caller's explicit choice wins over routing for the rest of the session. */
        @Override
        public synchronized void useModel(String model) {
            if (model == null || model.isBlank()) {
                return;
            }
            pinned = true;
            switchTo(model.strip());
        }

        private String route() {
            if (!pinned) {
                switchTo(settings.modelFor(toolRounds));
            }
            return model;
        }

        private void switchTo(String next) {
            if (!next.equals(model)) {
                inner.useModel(next);
                model = next;
            }
        }
    }
}
