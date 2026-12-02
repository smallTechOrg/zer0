package com.zer0.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.zer0.agent.CorrectionDetector;
import com.zer0.agent.OpenAiCompatibleLlmClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Real model through router0 (or any OpenAI-compatible endpoint): proves the one-shot classify call is accepted (no
 * forced tool_choice) and classifies correctly. Needs ZER0_LIVE=1 and ZER0_LLM_API_KEY; ZER0_LLM_BASE_URL defaults to
 * router0 and ZER0_LLM_MODEL to claude-sonnet-5-5.
 */
@EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
class LiveCorrectionDetectorCheck {

    private final CorrectionDetector detector = new CorrectionDetector(
            new OpenAiCompatibleLlmClient(
                    System.getenv().getOrDefault("ZER0_LLM_BASE_URL", "https://api.router0.smalltech.in/v1"),
                    System.getenv().getOrDefault("ZER0_LLM_MODEL", "claude-sonnet-5-5"),
                    System.getenv("ZER0_LLM_API_KEY")));

    @Test
    void detectsAClearCorrection() {
        var result = detector.check("What is the refund window for monthly customers?",
                "Monthly customers have 21 days for a refund.", "that's wrong, since November it's 30 days");
        System.out.println("LIVE correction result=" + result);
        assertThat(result).as("check must not fail").isNotNull();
        assertThat(result.correction()).isNotBlank();
    }

    @Test
    void ignoresAFollowUpQuestion() {
        var result = detector.check("What is the refund window for monthly customers?",
                "Monthly customers have 21 days for a refund.", "and what about annual plans?");
        System.out.println("LIVE non-correction result=" + result);
        assertThat(result).as("check must not fail").isNotNull();
        assertThat(result.correction()).isNull();
    }

    @Test
    void ignoresThanks() {
        var result = detector.check("What is the refund window for monthly customers?",
                "Monthly customers have 21 days for a refund.", "thanks, that helps");
        System.out.println("LIVE thanks result=" + result);
        assertThat(result).as("check must not fail").isNotNull();
        assertThat(result.correction()).isNull();
    }
}
