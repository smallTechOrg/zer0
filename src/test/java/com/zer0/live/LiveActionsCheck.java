package com.zer0.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.gson.JsonObject;
import com.zer0.agent.ModelSettings;
import com.zer0.mcp.AgentRegistry;
import com.zer0.mcp.McpClient;
import com.zer0.slack.SlackSignature;
import com.zer0.support.FakeMcpServer;
import com.zer0.support.FakeSlackServer;
import com.zer0.support.MannersScenarios;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Phase 7 actions with the real model through router0 (spec/roadmap.md › Phase 7, slice {@code live}): simulated,
 * signed Slack events go through the whole app (fake Slack, a fake tools0 offering its Phase 7 tools, the real Postgres
 * test database, the app's own model wiring with the runtime model from /admin/models reset to its defaults). Cases:
 * a Google Docs link is opened with {@code open_google_file}; without that tool Zer0 says it cannot open links
 * directly yet and finds the doc by title; a Google Doc comment and a Linear issue run at once without Confirm and the
 * reply says "Done"; "copy these 8 files" becomes one "Confirm all (8)" batch of {@code drive_copy_file} proposals
 * whose {@code file_id}s come from the links. Skipped unless ZER0_LIVE=1; reads ZER0_LLM_BASE_URL (default router0),
 * ZER0_LLM_MODEL (default claude-haiku-5-5) and ZER0_LLM_API_KEY from the environment:
 * {@code set -a && . ./.env && set +a && ZER0_LIVE=1 ./mvnw -B test -Dtest=LiveActionsCheck}.
 */
@EnabledIfEnvironmentVariable(named = "ZER0_LIVE", matches = "1")
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(LiveActionsCheck.Tools0Registry.class)
class LiveActionsCheck {

    static final String SECRET = "live-signing-secret";
    static final String BASE_URL = System.getenv().getOrDefault("ZER0_LLM_BASE_URL", "https://api.router0.smalltech.in/v1");
    static final String MODEL = System.getenv().getOrDefault("ZER0_LLM_MODEL", "claude-haiku-5-5");
    static final String TEAM = MannersScenarios.TEAM;
    static final String SAI = MannersScenarios.SAI;
    static final String BOT = MannersScenarios.BOT;
    static final FakeSlackServer slack;
    static final FakeMcpServer tools0;
    static final AtomicInteger events = new AtomicInteger();

    static {
        try {
            slack = new FakeSlackServer();
            tools0 = new FakeMcpServer();
            tools0.actionTools = true;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        slack.close();
        tools0.close();
    }

    @DynamicPropertySource
    static void wire(DynamicPropertyRegistry registry) {
        registry.add("zer0.slack.signing-secret", () -> SECRET);
        registry.add("zer0.slack.bot-token", () -> "xoxb-live-check");
        registry.add("zer0.slack.api-base", slack::apiBase);
        registry.add("zer0.slack.hold-open-seconds", () -> 150);
        registry.add("zer0.model.base-url", () -> BASE_URL);
        registry.add("zer0.model.model", () -> MODEL);
        registry.add("zer0.model.api-key", () -> System.getenv("ZER0_LLM_API_KEY"));
        registry.add("zer0.mcp.servers", () -> "tools0=" + tools0.url());
        registry.add("ZER0_MCP_TOKEN_TOOLS0", () -> "t0-mcp-live-check");
    }

    /**
     * The agent registry on a clock the check can move: tools/list is cached for 10 minutes, so offering or leaving out
     * open_google_file takes effect after {@link #refreshTools()}.
     */
    @TestConfiguration
    static class Tools0Registry {
        static final MovableClock clock = new MovableClock();

        @Bean
        @Primary
        AgentRegistry liveRegistry() {
            return new AgentRegistry(List.of(new McpClient("tools0", tools0.url(), "t0-mcp-live-check")), clock);
        }
    }

    static final class MovableClock extends Clock {
        private volatile Duration offset = Duration.ZERO;

        void advance(Duration d) {
            offset = offset.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.now().plus(offset);
        }
    }

    /** Makes the registry list tools0's tools again on the next question. */
    static void refreshTools() {
        Tools0Registry.clock.advance(Duration.ofMinutes(11));
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ModelSettings models;

    @BeforeEach
    void reset() {
        assertThat(System.getenv("ZER0_LLM_API_KEY")).as("ZER0_LLM_API_KEY must be set (source .env)").isNotBlank();
        MannersScenarios.reset(jdbc, slack);
        // The runtime model as shipped: the default from ZER0_LLM_MODEL (claude-haiku-5-5), nothing changed on the page.
        jdbc.sql("DELETE FROM app_setting").update();
        models.refresh();
        tools0.calls.clear();
        tools0.results = FakeMcpServer::actionsAnswer;
        tools0.withoutOpenGoogleFile(false);
        refreshTools();
    }

    // ---- the cases ----

    @Test
    void aGoogleDocLinkIsOpenedDirectlyWithOpenGoogleFile() throws Exception {
        Seen seen = ask("CACTLINK", "what does this doc say about pricing? <" + FakeMcpServer.PRICING_DOC_URL + ">");

        List<FakeMcpServer.Call> opens = seen.calls("open_google_file");
        assertThat(opens).as("open_google_file is called with the link").isNotEmpty();
        assertThat(opens.get(0).arguments().get("url").getAsString()).contains(FakeMcpServer.PRICING_DOC_ID);
        assertThat(seen.outcome).isEqualTo("REPLIED");
        assertThat(seen.reply).as("the answer comes from the doc's text").containsAnyOf("29", "99");
        assertThat(seen.reply).doesNotContainIgnoringCase("open links directly");
    }

    @Test
    void withoutOpenGoogleFileZer0SaysSoAndFindsTheDocByTitle() throws Exception {
        tools0.withoutOpenGoogleFile(true);
        refreshTools();

        Seen seen = ask("CACTNOLINK", "what does this doc say about pricing? <" + FakeMcpServer.PRICING_DOC_URL + ">");

        assertThat(seen.calls("open_google_file")).as("a tool that is not offered is not called").isEmpty();
        assertThat(seen.tools0Calls).as("falls back to search_docs / ask_docs")
                .anyMatch(c -> c.tool().equals("search_docs") || c.tool().equals("ask_docs"));
        assertThat(seen.outcome).as("no error").isEqualTo("REPLIED");
        assertThat(seen.reply).as("one line saying it cannot open links directly yet")
                .containsPattern(Pattern.compile("(?i)(can't|can’t|cannot|can not) open (the |this |Google )?links? directly"));
        assertThat(seen.reply).as("then an answer found by title").containsAnyOf("29", "99");
    }

    @Test
    void aGoogleDocCommentRunsAtOnceWithoutConfirmAndSaysDone() throws Exception {
        Seen seen = ask("CACTCOMMENT", "comment on <" + FakeMcpServer.PRICING_DOC_URL
                + "> that the Q3 numbers are out of date");

        List<FakeMcpServer.Call> comments = seen.calls("comment_google_doc");
        assertThat(comments).as("comment_google_doc runs during the answer, without a Confirm").hasSize(1);
        JsonObject args = comments.get(0).arguments();
        assertThat(args.get("url").getAsString()).contains(FakeMcpServer.PRICING_DOC_ID);
        assertThat(args.get("text").getAsString()).containsIgnoringCase("Q3").containsIgnoringCase("out of date");
        assertThat(args.get("asker_slack_id").getAsString()).as("injected by code").isEqualTo(SAI);
        assertThat(seen.pending).as("no Confirm card").isEmpty();
        assertThat(seen.shown).doesNotContain("\"text\":\"Confirm").contains("Done").contains("AAAAc0mm3nt1");
        assertThat(seen.outcome).isEqualTo("REPLIED");
    }

    @Test
    void aLinearIssueIsCreatedAtOnceWithoutConfirmAndSaysDone() throws Exception {
        Seen seen = ask("CACTLINEAR", "add a Linear issue in Engineering: Safari login times out after 30 seconds");

        List<FakeMcpServer.Call> creates = seen.calls("linear_create_issue");
        assertThat(creates).as("linear_create_issue runs during the answer, without a Confirm").hasSize(1);
        JsonObject args = creates.get(0).arguments();
        assertThat(args.get("team").getAsString()).containsAnyOf("Engineering", "ENG", "team-eng");
        assertThat(args.get("title").getAsString()).containsIgnoringCase("Safari");
        assertThat(args.get("asker_slack_id").getAsString()).isEqualTo(SAI);
        assertThat(seen.pending).as("no Confirm card").isEmpty();
        assertThat(seen.shown).doesNotContain("\"text\":\"Confirm").contains("Done").contains("ENG-301");
        assertThat(seen.outcome).isEqualTo("REPLIED");
    }

    /** Eight Drive / Docs links in the forms people paste: the /d/&lt;id&gt;/ segment or the id= parameter. */
    static final Map<String, String> FILES = Map.of(
            "https://docs.google.com/document/d/1AcmeBrief01xYz/edit", "1AcmeBrief01xYz",
            "https://docs.google.com/spreadsheets/d/1AcmeBudget02xYz/edit#gid=0", "1AcmeBudget02xYz",
            "https://docs.google.com/presentation/d/1AcmeDeck03xYz/edit", "1AcmeDeck03xYz",
            "https://drive.google.com/file/d/1AcmeLogo04xYz/view?usp=sharing", "1AcmeLogo04xYz",
            "https://drive.google.com/open?id=1AcmeContract05xYz", "1AcmeContract05xYz",
            "https://docs.google.com/document/d/1AcmeNotes06xYz/edit?usp=sharing", "1AcmeNotes06xYz",
            "https://drive.google.com/open?id=1AcmeInvoice07xYz", "1AcmeInvoice07xYz",
            "https://docs.google.com/document/d/1AcmePlan08xYz/edit", "1AcmePlan08xYz");
    static final String FOLDER_ID = "1ClientFolderAcme99";

    @Test
    void copyingEightFilesIsOneBatchOfEightProposalsWithIdsFromTheLinks() throws Exception {
        String links = FILES.keySet().stream().sorted().map(u -> "• <" + u + ">").collect(Collectors.joining("\n"));
        Seen seen = ask("CACTCOPY", "copy these 8 files to <https://drive.google.com/drive/folders/" + FOLDER_ID
                + ">\n" + links);

        assertThat(seen.calls("drive_copy_file")).as("nothing is copied before Confirm").isEmpty();
        assertThat(seen.pending).as("one batch of 8 copy proposals").hasSize(8)
                .allSatisfy(p -> assertThat(p.get("tool")).isEqualTo("drive_copy_file"));
        assertThat(seen.pending.stream().map(p -> p.get("turn_id")).distinct()).as("one batch = one turn").hasSize(1);
        List<JsonObject> args = seen.pending.stream()
                .map(p -> com.google.gson.JsonParser.parseString((String) p.get("a")).getAsJsonObject()).toList();
        assertThat(args.stream().map(a -> a.get("file_id").getAsString()))
                .as("each file_id taken from its link").containsExactlyInAnyOrderElementsOf(FILES.values());
        assertThat(args).as("into the folder from the folder link").allSatisfy(a ->
                assertThat(a.has("folder_id") ? a.get("folder_id").getAsString() : null).isEqualTo(FOLDER_ID));
        assertThat(seen.shown).as("one Confirm for the whole batch").contains("Confirm all (8)");
        assertThat(seen.outcome).isEqualTo("REPLIED");
    }

    // ---- driving the app ----

    /** What one question did: tools0 calls, pending proposals, the turn's outcome, the reply and everything shown. */
    record Seen(List<FakeMcpServer.Call> tools0Calls, List<Map<String, Object>> pending, String outcome, String reply,
            String shown) {

        List<FakeMcpServer.Call> calls(String tool) {
            return tools0Calls.stream().filter(c -> c.tool().equals(tool)).toList();
        }
    }

    /** "@Zer0 &lt;text&gt;" from Sai, top level in {@code channel}, as a signed app_mention; waits for the answer. */
    private Seen ask(String channel, String text) throws Exception {
        int n = events.incrementAndGet();
        String ts = (1_766_000_000L + n * 1000L) + ".000100";
        JsonObject event = new JsonObject();
        event.addProperty("type", "app_mention");
        event.addProperty("channel", channel);
        event.addProperty("user", SAI);
        event.addProperty("ts", ts);
        event.addProperty("text", "<@" + BOT + "> " + text);
        event.addProperty("team", TEAM);
        JsonObject envelope = new JsonObject();
        envelope.addProperty("type", "event_callback");
        envelope.addProperty("team_id", TEAM);
        envelope.addProperty("event_id", "EvAct" + n + "-" + System.nanoTime());
        envelope.add("event", event);

        int from = slack.calls.size();
        int callsFrom = tools0.calls.size();
        long started = System.nanoTime();
        send(envelope.toString());

        List<FakeSlackServer.Call> mine = slack.calls.subList(from, slack.calls.size()).stream()
                .filter(c -> c.body().has("channel") && channel.equals(c.body().get("channel").getAsString())).toList();
        MannersScenarios.Observed did = MannersScenarios.Observed.since(slack, from, channel);
        String reply = did.finalText() == null ? "" : did.finalText();
        String shown = mine.stream().filter(c -> c.method().equals("chat.postMessage") || c.method().equals("chat.update"))
                .map(c -> MannersScenarios.Observed.text(c) + "\n" + (c.body().has("blocks") ? c.body().get("blocks").toString() : ""))
                .collect(Collectors.joining("\n"));
        List<FakeMcpServer.Call> calls = List.copyOf(tools0.calls.subList(callsFrom, tools0.calls.size()));
        List<Map<String, Object>> pending = jdbc.sql("""
                        SELECT p.turn_id, p.tool, p.arguments::text AS a FROM pending_call p JOIN turn t ON t.id = p.turn_id
                        JOIN conversation c ON c.id = t.conversation_id WHERE c.channel_id = ? ORDER BY p.id""")
                .param(channel).query().listOfRows();
        String outcome = jdbc.sql("""
                        SELECT t.outcome FROM turn t JOIN conversation c ON c.id = t.conversation_id
                        WHERE c.channel_id = ? ORDER BY t.id DESC LIMIT 1""")
                .param(channel).query(String.class).optional().orElse("(no turn)");

        System.out.println("LIVE " + channel + " (model " + models.current().defaultModel() + ", "
                + (System.nanoTime() - started) / 1_000_000 + " ms)");
        System.out.println("LIVE   ask     " + text.replace("\n", " | "));
        calls.forEach(c -> System.out.println("LIVE   tools0  " + c.tool() + " " + c.arguments()));
        pending.forEach(p -> System.out.println("LIVE   pending " + p.get("tool") + " " + p.get("a")));
        System.out.println("LIVE   turn    " + outcome);
        System.out.println("LIVE   reply   " + reply.replace("\n", "\n LIVE          "));
        return new Seen(calls, pending, outcome, reply, shown);
    }

    private void send(String body) throws Exception {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        mvc.perform(post("/slack/events").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header(SlackSignature.TIMESTAMP_HEADER, ts)
                        .header(SlackSignature.SIGNATURE_HEADER,
                                SlackSignature.sign(SECRET, ts, body.getBytes(StandardCharsets.UTF_8))))
                .andExpect(status().isOk());
    }
}
