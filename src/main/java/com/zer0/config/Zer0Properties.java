package com.zer0.config;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Every Zer0 setting, bound from {@code zer0.*} (environment variables ZER0_*). */
@ConfigurationProperties(prefix = "zer0")
public record Zer0Properties(Model model, BigDecimal monthlyBudgetUsd, Slack slack, Mcp mcp, String adminToken) {

    public record Model(String anthropicApiKey, String anthropicModel, String baseUrl, String model, String apiKey,
            BigDecimal inputPricePerMtok, BigDecimal outputPricePerMtok, int maxSteps) {

        /** True when an OpenAI-compatible endpoint is configured; it then wins over Anthropic. */
        public boolean openAiCompatible() {
            return hasText(baseUrl) && hasText(model);
        }

        public boolean configured() {
            return openAiCompatible() || hasText(anthropicApiKey);
        }

        public String activeModel() {
            return openAiCompatible() ? model : anthropicModel;
        }

        public BigDecimal cost(long inputTokens, long outputTokens) {
            BigDecimal in = inputPricePerMtok == null ? BigDecimal.ZERO : inputPricePerMtok;
            BigDecimal out = outputPricePerMtok == null ? BigDecimal.ZERO : outputPricePerMtok;
            return BigDecimal.valueOf(inputTokens).multiply(in).add(BigDecimal.valueOf(outputTokens).multiply(out))
                    .divide(BigDecimal.valueOf(1_000_000), 6, RoundingMode.HALF_UP);
        }
    }

    public record Slack(String botToken, String signingSecret, int holdOpenSeconds, String apiBase) {

        public boolean configured() {
            return hasText(botToken) && hasText(signingSecret);
        }

        public Duration holdOpen() {
            return Duration.ofSeconds(Math.max(1, holdOpenSeconds));
        }
    }

    public record Mcp(String servers) {}

    /** True when ZER0_ADMIN_TOKEN is set; without it the /admin endpoints answer 401 to everyone. */
    public boolean adminEnabled() {
        return hasText(adminToken);
    }

    public boolean capped() {
        return monthlyBudgetUsd != null && monthlyBudgetUsd.signum() > 0;
    }

    static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
