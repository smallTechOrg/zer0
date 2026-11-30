package com.zer0.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.zer0.agent.AnthropicLlmClient;
import com.zer0.agent.CorrectionDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Real model: proves the forced-tool one-shot call is accepted and classifies correctly. Needs ZER0_LIVE=1. */
@EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
class LiveCorrectionDetectorCheck {

    private final CorrectionDetector detector = new CorrectionDetector(
            new AnthropicLlmClient(System.getenv("ZER0_ANTHROPIC_API_KEY"), "claude-sonnet-5-5"));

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
}
