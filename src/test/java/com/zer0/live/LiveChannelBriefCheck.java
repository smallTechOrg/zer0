package com.zer0.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.zer0.agent.LlmClient;
import com.zer0.agent.ModelSettings;
import com.zer0.agent.OpenAiCompatibleLlmClient;
import com.zer0.agent.RoutingLlmClient;
import com.zer0.memory.BackgroundBudget;
import com.zer0.memory.ChannelBriefs;
import com.zer0.memory.ChannelMessages;
import com.zer0.support.FakeSlackServer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The real model writes a channel brief (SMA-191 Phase 8 `live` slice): a 60-message fixture of a channel, 20 of them
 * Trello notifications, through the default model (router0, ZER0_LLM_MODEL, default claude-haiku-5-5) and the real
 * {@link ChannelBriefs} path (stored messages, noise filter, write_brief, background spend). The brief must name the
 * channel's purpose and the open ask with a real thread link (/archives/<channel>/p<ts>), carry no Trello noise and
 * stay within 1500 characters. Skipped unless
 * ZER0_LIVE=1; reads ZER0_LLM_BASE_URL (default router0), ZER0_LLM_MODEL and ZER0_LLM_API_KEY from the environment:
 * {@code set -a && . ./.env && set +a && ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveChannelBriefCheck}.
 */
@EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
@SpringBootTest
@ActiveProfiles("test")
@Import(LiveChannelBriefCheck.RealModel.class)
class LiveChannelBriefCheck {

    static final String BASE_URL = System.getenv().getOrDefault("ZER0_LLM_BASE_URL", "https://api.router0.smalltech.in/v1");
    static final String MODEL = ModelSettings.envDefault(System.getenv("ZER0_LLM_MODEL"));
    static final String CHANNEL = "CLIVEBRIEF";
    static final FakeSlackServer slack;

    static {
        try {
            slack = new FakeSlackServer();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        slack.names.put("USAI", "Sai");
        slack.names.put("UVAR", "Vartika");
        slack.names.put("URAVI", "Ravi");
    }

    @AfterAll
    static void stop() {
        slack.close();
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
        registry.add("zer0.slack.bot-token", () -> "xoxb-live-check");
        registry.add("zer0.slack.api-base", slack::apiBase);
    }

    @TestConfiguration
    static class RealModel {
        @Bean
        @Primary
        LlmClient liveModel() {
            String key = System.getenv("ZER0_LLM_API_KEY");
            assertThat(key).as("ZER0_LLM_API_KEY must be set for the live check").isNotBlank();
            return new RoutingLlmClient(new OpenAiCompatibleLlmClient(BASE_URL, MODEL, key),
                    () -> ModelSettings.Snapshot.defaults(MODEL));
        }
    }

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ChannelMessages messages;

    @Autowired
    ChannelBriefs briefs;

    @Autowired
    BackgroundBudget budget;

    /** 40 human messages about the pricing-page launch (one open ask) interleaved with 20 Trello notifications. */
    static List<ChannelMessages.Message> fixture(Instant start) {
        String[][] human = {
            {"USAI", "Kicking off #growth-launch: this channel is for shipping the new pricing page by Dec 20."},
            {"UVAR", "I'll own the design of the pricing page. Three tiers: Starter, Team, Business."},
            {"URAVI", "I'll do the frontend and the Stripe checkout."},
            {"USAI", "Great. Starter at $19, Team at $49, Business is 'talk to us'."},
            {"UVAR", "First mockups are up in Figma, feedback welcome."},
            {"URAVI", "Looks good. Do we show annual discounts?"},
            {"USAI", "Yes, 2 months free on annual."},
            {"UVAR", "Updated the mockup with the annual toggle."},
            {"URAVI", "Checkout flow is wired to Stripe test mode."},
            {"USAI", "Can we add a FAQ under the tiers?"},
            {"UVAR", "Sure, I'll draft 5 FAQ entries."},
            {"URAVI", "Webhooks for subscription created and cancelled are in."},
            {"USAI", "Nice. What about invoices for Indian customers with GST?"},
            {"URAVI", "Stripe Tax handles GST, I'll turn it on."},
            {"UVAR", "FAQ draft is in the doc, please review."},
            {"USAI", "FAQ reads well. One change: refund policy is 30 days."},
            {"UVAR", "Done, changed to 30 days."},
            {"URAVI", "Staging deploy of the pricing page is live."},
            {"USAI", "Checked staging on mobile, the tier cards overlap on small screens."},
            {"UVAR", "I'll fix the card spacing for mobile."},
            {"URAVI", "Mobile fix merged, staging updated."},
            {"USAI", "Looks right now."},
            {"UVAR", "Should the Business tier have a contact form or a Calendly link?"},
            {"USAI", "Calendly link, simpler."},
            {"URAVI", "Calendly link added."},
            {"USAI", "@Ravi can you send me the Stripe webhook error logs from staging by Friday? I want to check the failed payments before launch."},
            {"UVAR", "Hero copy options are in the doc: 'Pricing that grows with you' is my pick."},
            {"USAI", "Agree on the hero copy."},
            {"URAVI", "Analytics events for tier clicks are in."},
            {"UVAR", "Added the comparison table below the tiers."},
            {"USAI", "Comparison table is great, keep it."},
            {"URAVI", "Load test on checkout: fine up to 200 rps."},
            {"UVAR", "Final design review tomorrow 11am?"},
            {"USAI", "11am works."},
            {"URAVI", "11am works for me too."},
            {"UVAR", "Design review done, two small copy fixes left."},
            {"USAI", "Launch date stays Dec 20."},
            {"URAVI", "I'll prepare the production deploy checklist."},
            {"UVAR", "Copy fixes done."},
            {"USAI", "Thanks all, we're on track for Dec 20."},
        };
        String[] trello = {
            "Card \"Pricing mockups\" moved to Done", "Card \"FAQ draft\" added to In Progress",
            "Card \"Stripe webhooks\" moved to Review", "Card \"Mobile spacing\" added to To Do",
            "Vartika commented on \"Hero copy\"", "Card \"Analytics events\" moved to Done",
        };
        List<ChannelMessages.Message> out = new ArrayList<>();
        int n = 0;
        int t = 0;
        for (int i = 0; i < human.length; i++) {
            out.add(new ChannelMessages.Message(CHANNEL, ts(start, ++n), null, human[i][0], null, null, human[i][1]));
            if (i % 2 == 1 && t < 20) {
                out.add(new ChannelMessages.Message(CHANNEL, ts(start, ++n), null, null, "BTRELLO", "bot_message",
                        "Trello: " + trello[t % trello.length] + " on board Growth Launch (#" + (t + 1) + ")"));
                t++;
            }
        }
        return out;
    }

    static String ts(Instant start, int n) {
        return (start.getEpochSecond() + n * 600L) + ".000100";
    }

    @Test
    void theRealModelWritesAShortBriefWithPurposeAndTheOpenAskAndNoTrelloNoise() {
        jdbc.sql("DELETE FROM slack_message WHERE channel_id = ?").param(CHANNEL).update();
        jdbc.sql("DELETE FROM channel_brief WHERE channel_id = ?").param(CHANNEL).update();
        jdbc.sql("INSERT INTO channel_setting (channel_id, team_id, name) VALUES (?, 'T1', 'growth-launch') "
                + "ON CONFLICT (channel_id) DO UPDATE SET name = EXCLUDED.name").param(CHANNEL).update();
        List<ChannelMessages.Message> fixture = fixture(Instant.now().minusSeconds(3 * 24 * 3600));
        assertThat(fixture).hasSize(60);
        assertThat(fixture.stream().filter(m -> m.botId() != null)).hasSize(20);
        fixture.forEach(messages::store);

        var spentBefore = budget.spentThisMonth();
        long start = System.nanoTime();
        assertThat(briefs.refreshChannel(CHANNEL)).as("the model wrote a brief").isTrue();
        long ms = (System.nanoTime() - start) / 1_000_000;

        ChannelBriefs.Brief brief = briefs.brief(CHANNEL).orElseThrow();
        String text = brief.text();
        System.out.println("LIVE brief model=" + MODEL + " ms=" + ms + " chars=" + text.length() + "\n" + text);
        System.out.println("LIVE brief json=" + brief.brief());
        String lower = text.toLowerCase(Locale.ROOT);
        assertThat(text.length()).isLessThanOrEqualTo(ChannelBriefs.MAX_TEXT);
        assertThat(lower).as("purpose: the pricing page").contains("pricing");
        assertThat(lower).as("the open ask: Ravi's webhook logs").contains("ravi").containsAnyOf("webhook", "log");
        assertThat(lower).as("no Trello noise").doesNotContain("trello").doesNotContain("moved to done")
                .doesNotContain("board growth launch");
        assertThat(brief.brief().get("open_asks")).asList().isNotEmpty();
        String askTs = fixture.stream().filter(m -> m.text().startsWith("@Ravi can you send")).findFirst().orElseThrow()
                .ts();
        assertThat(text).as("the open ask carries a real thread link")
                .contains("<" + FakeSlackServer.DEFAULT_WORKSPACE_URL + "archives/" + CHANNEL + "/p"
                        + askTs.replace(".", "") + "|thread>");
        assertThat(brief.lastTs()).isEqualTo(fixture.stream().filter(m -> m.botId() == null).toList().getLast().ts());
        assertThat(budget.spentThisMonth()).isGreaterThan(spentBefore);
    }
}
