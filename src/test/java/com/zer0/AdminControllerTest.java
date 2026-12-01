package com.zer0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.agent.Zer0Agent;
import com.zer0.agent.Zer0Agent.Outcome;
import com.zer0.agent.Zer0Agent.ToolUse;
import com.zer0.log.ConversationLog;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** GET /admin/turns and /admin/feedback/summary with ZER0_ADMIN_TOKEN set. */
@SpringBootTest(properties = "zer0.admin-token=" + AdminControllerTest.TOKEN)
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AdminControllerTest {

    static final String TOKEN = "test-admin-token-5f1c";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ConversationLog log;

    @BeforeEach
    void reset() {
        jdbc.sql("TRUNCATE feedback, turn, conversation RESTART IDENTITY CASCADE").update();
        com.zer0.support.IdentityData.reset(jdbc);
    }

    @Test
    void refusesRequestsWithoutTheToken() throws Exception {
        turn(log.conversation("D1", "", true, null), "UASKER", "secret question", "secret reply");
        for (String path : List.of("/admin/turns", "/admin/feedback/summary")) {
            String none = mvc.perform(get(path)).andExpect(status().isUnauthorized())
                    .andReturn().getResponse().getContentAsString();
            assertThat(none).doesNotContain("secret");
            for (String auth : List.of("Bearer wrong", "Bearer " + TOKEN + "x", "Bearer", "Bearer ", TOKEN,
                    "Basic " + TOKEN, "")) {
                String body = mvc.perform(get(path).header("Authorization", auth))
                        .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
                assertThat(body).as(auth).doesNotContain("secret").doesNotContain(TOKEN);
            }
            // The token in the query string is not accepted either.
            mvc.perform(get(path).param("token", TOKEN)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void listsATurnWithItsToolsAndRatings() throws Exception {
        long dm = log.conversation("D1", "", true, null);
        long id = log.insert(dm, "UASKER", "What is the refund window?", new Zer0Agent.Reply(Outcome.REPLIED,
                "Monthly customers have 21 days.", List.of(), List.of(new Zer0Agent.AgentInteraction("tools0", 7)),
                List.of(new ToolUse("tools0__ask_docs", false, 1234), new ToolUse("sales0__find_lead", true, 5)),
                300, 30, new BigDecimal("0.000900"), new BigDecimal("0.012000"), 2, null, List.of(), null));
        log.setDuration(id, 4321);
        assertThat(log.feedback(id, "UASKER", "down")).isTrue();
        assertThat(log.feedback(id, "UOTHER", "up")).isTrue();

        JsonArray turns = turns("");
        assertThat(turns).hasSize(1);
        JsonObject t = turns.get(0).getAsJsonObject();
        assertThat(t.get("id").getAsLong()).isEqualTo(id);
        assertThat(java.time.Instant.parse(t.get("time").getAsString())).isBefore(java.time.Instant.now().plusSeconds(5));
        assertThat(t.get("askerSlackId").getAsString()).isEqualTo("UASKER");
        assertThat(t.get("channelKind").getAsString()).isEqualTo("dm");
        assertThat(t.get("question").getAsString()).isEqualTo("What is the refund window?");
        assertThat(t.get("reply").getAsString()).isEqualTo("Monthly customers have 21 days.");
        assertThat(t.get("replyTruncated").getAsBoolean()).isFalse();
        assertThat(t.get("outcome").getAsString()).isEqualTo("REPLIED");
        assertThat(t.get("inputTokens").getAsLong()).isEqualTo(300);
        assertThat(t.get("outputTokens").getAsLong()).isEqualTo(30);
        assertThat(t.get("costUsd").getAsBigDecimal()).isEqualByComparingTo("0.0009");
        assertThat(t.get("agentCostUsd").getAsBigDecimal()).isEqualByComparingTo("0.012");
        assertThat(t.get("durationMs").getAsLong()).isEqualTo(4321);
        assertThat(t.get("error").isJsonNull()).isTrue();

        JsonArray tools = t.getAsJsonArray("tools");
        assertThat(tools).hasSize(2);
        JsonObject first = tools.get(0).getAsJsonObject();
        assertThat(first.get("agent").getAsString()).isEqualTo("tools0");
        assertThat(first.get("name").getAsString()).isEqualTo("tools0__ask_docs");
        assertThat(first.get("error").getAsBoolean()).isFalse();
        assertThat(first.get("durationMs").getAsLong()).isEqualTo(1234);
        assertThat(tools.get(1).getAsJsonObject().get("agent").getAsString()).isEqualTo("sales0");
        assertThat(tools.get(1).getAsJsonObject().get("error").getAsBoolean()).isTrue();

        JsonArray ratings = t.getAsJsonArray("ratings");
        assertThat(ratings).hasSize(2);
        assertThat(ratings.get(0).getAsJsonObject().get("userId").getAsString()).isEqualTo("UASKER");
        assertThat(ratings.get(0).getAsJsonObject().get("rating").getAsString()).isEqualTo("down");
        assertThat(ratings.get(0).getAsJsonObject().get("time").getAsString()).isNotBlank();
        assertThat(ratings.get(1).getAsJsonObject().get("rating").getAsString()).isEqualTo("up");
    }

    @Test
    void showsChannelKindRefusalsErrorsAndCutsLongReplies() throws Exception {
        long priv = log.conversation("G1", "1.1", false, true);
        long pub = log.conversation("C1", "1.1", false, false);
        long unknown = log.conversation("C2", "1.1", false, null);
        turn(priv, "U1", "long one", "x".repeat(5000));
        log.insertRefused(pub, "U2", "over budget?", "The monthly budget is used up.");
        log.insert(unknown, "U3", "broken", new Zer0Agent.Reply(Outcome.ERROR, null, List.of(), List.of(), List.of(), 10,
                0, BigDecimal.ZERO, BigDecimal.ZERO, 1, "model refused: policy", List.of(), null));

        JsonArray turns = turns("");
        assertThat(turns).hasSize(3);
        JsonObject error = turns.get(0).getAsJsonObject();   // newest first
        assertThat(error.get("channelKind").getAsString()).isEqualTo("unknown");
        assertThat(error.get("outcome").getAsString()).isEqualTo("ERROR");
        assertThat(error.get("error").getAsString()).isEqualTo("model refused: policy");
        assertThat(error.get("reply").isJsonNull()).isTrue();
        assertThat(error.get("replyTruncated").getAsBoolean()).isFalse();
        assertThat(error.getAsJsonArray("tools")).isEmpty();
        assertThat(error.getAsJsonArray("ratings")).isEmpty();
        JsonObject refused = turns.get(1).getAsJsonObject();
        assertThat(refused.get("channelKind").getAsString()).isEqualTo("public");
        assertThat(refused.get("outcome").getAsString()).isEqualTo("REFUSED");
        JsonObject longOne = turns.get(2).getAsJsonObject();
        assertThat(longOne.get("channelKind").getAsString()).isEqualTo("private");
        assertThat(longOne.get("reply").getAsString()).hasSize(4000);
        assertThat(longOne.get("replyTruncated").getAsBoolean()).isTrue();
    }

    @Test
    void filtersByRatingAndSince() throws Exception {
        long c = log.conversation("D1", "", true, null);
        long old = turn(c, "U1", "old and liked", "a");
        long down = turn(c, "U1", "disliked", "b");
        long mixed = turn(c, "U1", "mixed", "c");
        long unrated = turn(c, "U1", "unrated", "d");
        jdbc.sql("UPDATE turn SET created_at = '2026-01-15T12:00:00Z' WHERE id = :id").param("id", old).update();
        jdbc.sql("UPDATE turn SET created_at = '2026-03-01T00:30:00Z' WHERE id = :id").param("id", down).update();
        log.feedback(old, "U1", "up");
        log.feedback(down, "U1", "down");
        log.feedback(mixed, "U1", "up");
        log.feedback(mixed, "U2", "down");

        assertThat(ids(turns("?rating=up"))).containsExactly(mixed, old);
        assertThat(ids(turns("?rating=down"))).containsExactly(mixed, down);
        assertThat(ids(turns("?rating=none"))).containsExactly(unrated);
        assertThat(ids(turns("?since=2026-03-01"))).containsExactly(unrated, mixed, down);
        assertThat(ids(turns("?since=2026-03-01T01:00:00Z"))).containsExactly(unrated, mixed);
        assertThat(ids(turns("?since=2026-03-01T02:00:00%2B02:00"))).containsExactly(unrated, mixed, down);
        assertThat(ids(turns("?since=2026-01-01&rating=up&limit=1"))).containsExactly(mixed);
        assertThat(ids(turns("?since=2999-01-01"))).isEmpty();

        for (String bad : List.of("?rating=sideways", "?since=yesterday", "?since=2026-13-40", "?limit=many")) {
            mvc.perform(get("/admin/turns" + bad).header("Authorization", "Bearer " + TOKEN))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void limitsTheNumberOfTurns() throws Exception {
        long c = log.conversation("D1", "", true, null);
        jdbc.sql("""
                INSERT INTO turn (conversation_id, slack_user_id, question, reply, outcome)
                SELECT :c, 'U1', 'q' || g, 'r', 'REPLIED' FROM generate_series(1, 205) g
                """).param("c", c).update();

        assertThat(turns("")).hasSize(50);
        assertThat(ids(turns("?limit=3"))).containsExactly(205L, 204L, 203L);
        assertThat(turns("?limit=200")).hasSize(200);
        assertThat(turns("?limit=100000")).hasSize(200);
        assertThat(turns("?limit=0")).hasSize(1);
        assertThat(turns("?limit=-5")).hasSize(1);
    }

    @Test
    void summarisesRatingsPerAgentForSevenAndThirtyDays() throws Exception {
        long c = log.conversation("D1", "", true, null);
        long docs = turn(c, "U1", "q1", "a", new ToolUse("tools0__ask_docs", false, 1),
                new ToolUse("tools0__search_docs", false, 1));
        long both = turn(c, "U1", "q2", "a", new ToolUse("tools0__ask_docs", false, 1),
                new ToolUse("sales0__find_lead", false, 1));
        long plain = turn(c, "U1", "q3", "a");
        long older = turn(c, "U1", "q4", "a", new ToolUse("sales0__find_lead", false, 1));
        long ancient = turn(c, "U1", "q5", "a", new ToolUse("tools0__ask_docs", false, 1));
        log.feedback(docs, "U1", "up");
        log.feedback(docs, "U2", "up");
        log.feedback(both, "U1", "down");
        log.feedback(plain, "U1", "up");
        log.feedback(older, "U1", "down");
        log.feedback(ancient, "U1", "down");
        jdbc.sql("UPDATE feedback SET created_at = now() - interval '10 days' WHERE turn_id = :id").param("id", older).update();
        jdbc.sql("UPDATE feedback SET created_at = now() - interval '40 days' WHERE turn_id = :id").param("id", ancient).update();

        JsonObject summary = json("/admin/feedback/summary");
        JsonObject week = summary.getAsJsonObject("last7Days");
        assertThat(counts(week)).containsExactly(3L, 1L);
        JsonObject weekAgents = week.getAsJsonObject("byAgent");
        assertThat(weekAgents.keySet()).containsExactlyInAnyOrder("tools0", "sales0", ConversationLog.NO_AGENT);
        assertThat(counts(weekAgents.getAsJsonObject("tools0"))).containsExactly(2L, 1L);   // two tools0 calls count once
        assertThat(counts(weekAgents.getAsJsonObject("sales0"))).containsExactly(0L, 1L);
        assertThat(counts(weekAgents.getAsJsonObject(ConversationLog.NO_AGENT))).containsExactly(1L, 0L);

        JsonObject month = summary.getAsJsonObject("last30Days");
        assertThat(counts(month)).containsExactly(3L, 2L);
        assertThat(counts(month.getAsJsonObject("byAgent").getAsJsonObject("tools0"))).containsExactly(2L, 1L);
        assertThat(counts(month.getAsJsonObject("byAgent").getAsJsonObject("sales0"))).containsExactly(0L, 2L);
    }

    @Test
    void summaryIsZeroWhenNothingWasRated() throws Exception {
        JsonObject summary = json("/admin/feedback/summary");
        assertThat(counts(summary.getAsJsonObject("last7Days"))).containsExactly(0L, 0L);
        assertThat(summary.getAsJsonObject("last30Days").getAsJsonObject("byAgent").keySet()).isEmpty();
    }

    private long turn(long conversation, String user, String question, String reply, ToolUse... tools) {
        return log.insert(conversation, user, question, new Zer0Agent.Reply(Outcome.REPLIED, reply, List.of(), List.of(),
                List.of(tools), 100, 10, new BigDecimal("0.000300"), BigDecimal.ZERO, 1, null, List.of(), null));
    }

    private JsonObject json(String path) throws Exception {
        return JsonParser.parseString(mvc.perform(get(java.net.URI.create(path))
                .header("Authorization", "Bearer " + TOKEN)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).getAsJsonObject();
    }

    private JsonArray turns(String query) throws Exception {
        return json("/admin/turns" + query).getAsJsonArray("turns");
    }

    private static List<Long> ids(JsonArray turns) {
        return turns.asList().stream().map(e -> e.getAsJsonObject().get("id").getAsLong()).toList();
    }

    private static List<Long> counts(JsonObject o) {
        return List.of(o.get("up").getAsLong(), o.get("down").getAsLong());
    }
}
