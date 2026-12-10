package com.zer0.proactive;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.mcp.AgentRegistry;
import com.zer0.mcp.McpClient;
import com.zer0.proactive.TrackedItems.Item;
import com.zer0.slack.AskerAccess;
import com.zer0.slack.ChannelSettings;
import com.zer0.slack.ReplyRenderer;
import com.zer0.slack.SlackApi;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Nudges (spec/slack-teammate.md › "Nudges"; spec/agent.md › "(c)"): rules and templates, no model. Facts come from
 * the agents (tools0 {@code linear_get_issue} / {@code trello_get_card}, sales0 {@code due_follow_ups} /
 * {@code company_details}), called as the item's owner (their own X-Zer0-Identity; an owner who is not linked to a
 * Zer0 account, or has no role on that agent, is skipped), and from stored thread messages (asks and review requests).
 * When tools0 does not offer a read tool, those items are not checked: no error, no guess, still tracked.
 *
 * <p>Rules: a Linear issue not done with no update for 7 days, a Trello card not done with no activity for 7 days, an
 * ask or review request with no reply from the person asked for 2 working days are <b>stale</b>; a due date today or
 * past (not done; for sales0 an overdue or due-today follow-up of the company) is <b>urgent</b>. Urgent items are
 * nudged at the next tick in working hours (Mon–Fri 09:30–19:00 Asia/Kolkata) in their original thread, mentioning the
 * assignee (or the owner); the rest wait for the weekly {@link Roundups roundup}. An item is nudged at most once a
 * week and twice in total, never in a quiet or Off channel or a quiet thread.
 */
@Component
public class Nudges {

    private static final Logger log = LoggerFactory.getLogger(Nudges.class);

    /** Working hours for nudges and roundups (spec/slack-teammate.md › Assumed). */
    public static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    public static final LocalTime START = LocalTime.of(9, 30);
    public static final LocalTime END = LocalTime.of(19, 0);

    public static final int STALE_DAYS = 7;
    public static final int ASK_WORKING_DAYS = 2;
    public static final int MAX_NUDGES = 2;
    public static final Duration NUDGE_EVERY = Duration.ofDays(7);
    /** An item is re-checked at most this often (Decided). */
    public static final Duration CHECK_EVERY = Duration.ofHours(4);
    /** Items checked per tick at most (the rest at the next tick). */
    public static final int CHECK_LIMIT = 40;
    /** A check older than this is not acted on (e.g. once tools0 stops offering a read tool). */
    public static final Duration FRESH = Duration.ofHours(24);
    /** Urgent nudges per channel per tick at most (the rest at the next tick). */
    public static final int URGENT_PER_CHANNEL = 3;

    public static final String TOOLS0 = "tools0";
    public static final String SALES0 = "sales0";
    public static final String LINEAR_GET = "linear_get_issue";
    public static final String TRELLO_GET = "trello_get_card";
    public static final String DUE_FOLLOW_UPS = "due_follow_ups";
    public static final String COMPANY_DETAILS = "company_details";

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);
    private static final Set<String> DONE_STATES = Set.of("completed", "canceled", "cancelled");

    /** What one {@link #checkItems()} did. {@code skipped}: not checked (tool not offered, no linked owner, error). */
    public record CheckResult(int checked, int skipped, int closed, int discovered) {}

    /** What one {@link #postUrgent()} did. */
    public record PostResult(int posted, int skipped) {}

    /** A posted nudge or roundup, for the admin page. */
    public record Sent(String kind, String channelId, String threadTs, String text, String messageTs, int items,
            OffsetDateTime at) {}

    private final JdbcClient jdbc;
    private final TrackedItems items;
    private final AgentRegistry agents;
    private final AskerAccess access;
    private final SlackApi slack;
    private final ChannelSettings settings;
    private final Clock clock;

    @Autowired
    public Nudges(JdbcClient jdbc, TrackedItems items, AgentRegistry agents, AskerAccess access, SlackApi slack,
            ChannelSettings settings) {
        this(jdbc, items, agents, access, slack, settings, Clock.systemUTC());
    }

    public Nudges(JdbcClient jdbc, TrackedItems items, AgentRegistry agents, AskerAccess access, SlackApi slack,
            ChannelSettings settings, Clock clock) {
        this.jdbc = jdbc;
        this.items = items;
        this.agents = agents;
        this.access = access;
        this.slack = slack;
        this.settings = settings;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- time

    /** True Monday to Friday, 09:30 to 19:00 Asia/Kolkata. */
    public static boolean workingHours(Instant now) {
        ZonedDateTime z = now.atZone(ZONE);
        LocalTime t = z.toLocalTime();
        return weekday(z.getDayOfWeek()) && !t.isBefore(START) && t.isBefore(END);
    }

    public boolean workingHours() {
        return workingHours(clock.instant());
    }

    /** Today in Asia/Kolkata. */
    public LocalDate today() {
        return LocalDate.now(clock.withZone(ZONE));
    }

    private static boolean weekday(DayOfWeek d) {
        return d != DayOfWeek.SATURDAY && d != DayOfWeek.SUNDAY;
    }

    /** {@code from} plus {@code n} working days (Mon–Fri, Asia/Kolkata), same time of day. */
    static Instant plusWorkingDays(Instant from, int n) {
        ZonedDateTime t = from.atZone(ZONE);
        int added = 0;
        while (added < n) {
            t = t.plusDays(1);
            if (weekday(t.getDayOfWeek())) {
                added++;
            }
        }
        return t.toInstant();
    }

    /** Full working days between {@code from} and {@code now} (at most 30). */
    static int workingDaysBetween(Instant from, Instant now) {
        int k = 0;
        while (k < 30 && !plusWorkingDays(from, k + 1).isAfter(now)) {
            k++;
        }
        return k;
    }

    /** May the item be nudged now: fewer than 2 nudges, none in the last 7 days. */
    public static boolean eligible(Item item, Instant now) {
        return !item.closed() && item.nudges() < MAX_NUDGES
                && (item.lastNudgedAt() == null || !item.lastNudgedAt().toInstant().plus(NUDGE_EVERY).isAfter(now));
    }

    /** Was the item checked recently enough to act on. */
    public static boolean fresh(Item item, Instant now) {
        return item.lastChecked() != null && item.lastChecked().toInstant().plus(FRESH).isAfter(now);
    }

    /** May Zer0 post unasked in this thread: the channel is On and the thread is not quiet. */
    public boolean canPostIn(String channelId, String threadTs) {
        return ChannelSettings.ON.equals(settings.mode(channelId))
                && (threadTs == null || !settings.threadQuiet(channelId, threadTs));
    }

    // ---------------------------------------------------------------- tools

    /** True when the agent offers the tool now (AgentRegistry's tool list). */
    public boolean offered(String server, String tool) {
        try {
            return agents.find(server + "__" + tool).isPresent();
        } catch (RuntimeException e) {
            log.warn("tool_list_failed server={} error={}", server, e.toString());
            return false;
        }
    }

    /** Per-run cache: whose identity resolved (or not) for which agent. */
    private final class Run {
        final Map<String, Optional<String>> identities = new HashMap<>();
        final Map<String, Optional<JsonObject>> followUps = new HashMap<>();
        final Map<String, Boolean> offered = new HashMap<>();

        boolean offered(String server, String tool) {
            return this.offered.computeIfAbsent(server + "__" + tool, k -> Nudges.this.offered(server, tool));
        }

        /** The owner's X-Zer0-Identity for the agent; empty when they are not linked or have no role there. */
        Optional<String> identity(String channelId, String ownerSlackId, String agent) {
            if (ownerSlackId == null) {
                return Optional.empty();
            }
            String team = items.teamOf(channelId).orElse(null);
            return identities.computeIfAbsent(team + "/" + ownerSlackId + "/" + agent, k -> {
                try {
                    AskerAccess.Asker asker = access.resolve(team, ownerSlackId);
                    if (asker.user() == null) {
                        return Optional.empty(); // not linked: Zer0 cannot act as them
                    }
                    return Optional.ofNullable(access.identity(asker, agent));
                } catch (RuntimeException e) {
                    log.warn("nudge_identity_failed owner={} error={}", ownerSlackId, e.toString());
                    return Optional.empty();
                }
            });
        }
    }

    private static Optional<JsonObject> structured(McpClient.Result r) {
        if (r == null || r.isError()) {
            return Optional.empty();
        }
        if (r.structured() != null) {
            return Optional.of(r.structured());
        }
        try {
            JsonElement e = JsonParser.parseString(r.text() == null ? "" : r.text());
            return e.isJsonObject() ? Optional.of(e.getAsJsonObject()) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private Optional<JsonObject> call(String server, String tool, JsonObject args, String identity) {
        try {
            return structured(agents.callDirect(server, tool, args, identity));
        } catch (RuntimeException e) {
            log.warn("nudge_check_failed server={} tool={} error={}", server, tool, e.toString());
            return Optional.empty();
        }
    }

    // ---------------------------------------------------------------- checks

    /**
     * Checks the items due for a check (at most {@value #CHECK_LIMIT}, each at most every 4 hours): asks and review
     * requests from the stored thread, Linear / Trello issues and sales0 companies from the agents as their owner.
     * First, when sales0 offers {@code due_follow_ups}, companies with overdue or due-today follow-ups that people
     * named in a thread are added to the watched items.
     */
    public CheckResult checkItems() {
        Run run = new Run();
        int discovered = discoverCompanies(run);
        int checked = 0;
        int skipped = 0;
        int closed = 0;
        Instant now = clock.instant();
        for (Item item : items.dueForCheck(CHECK_EVERY, CHECK_LIMIT)) {
            Optional<Boolean> done;
            try {
                done = switch (item.kind()) {
                    case TrackedItems.ASK, TrackedItems.REVIEW -> checkAsk(item, now);
                    case TrackedItems.LINEAR -> checkLinear(item, run);
                    case TrackedItems.TRELLO -> checkTrello(item, run);
                    case TrackedItems.SALES0 -> checkCompany(item, run);
                    default -> Optional.empty();
                };
            } catch (RuntimeException e) {
                log.warn("nudge_check_error item={} kind={} error={}", item.id(), item.kind(), e.toString());
                done = Optional.empty();
            }
            if (done.isEmpty()) {
                skipped++;
            } else {
                checked++;
                if (done.get()) {
                    closed++;
                }
            }
        }
        log.info("nudge_checks checked={} skipped={} closed={} discovered={}", checked, skipped, closed, discovered);
        return new CheckResult(checked, skipped, closed, discovered);
    }

    /** An ask: closed once the person asked replied in the thread; stale after 2 working days without a reply. */
    private Optional<Boolean> checkAsk(Item item, Instant now) {
        String askTs = item.text("ask_ts");
        Instant askedAt = com.zer0.memory.ChannelMessages.instantOf(askTs);
        if (askedAt == null || item.ownerSlackId() == null) {
            return Optional.empty();
        }
        long replies = jdbc.sql("""
                SELECT count(*) FROM slack_message WHERE channel_id = ? AND (ts = ? OR thread_ts = ?) AND user_id = ?
                  AND ts::numeric > CAST(? AS NUMERIC)""")
                .param(item.channelId()).param(item.threadTs()).param(item.threadTs()).param(item.ownerSlackId())
                .param(askTs).query(Long.class).single();
        Map<String, Object> s = new LinkedHashMap<>();
        if (replies > 0) {
            s.put("stale", false);
            s.put("urgent", false);
            items.saveCheck(item.id(), s, null, true);
            return Optional.of(true);
        }
        int days = workingDaysBetween(askedAt, now);
        s.put("working_days", days);
        s.put("stale", days >= ASK_WORKING_DAYS);
        s.put("urgent", false);
        s.put("mention", item.ownerSlackId());
        // The brief's "what" is already Slack-escaped text: decode first so it is escaped exactly once.
        String what = esc(unescape(item.text("what")));
        String asker = slackUserId(item.text("asker"));
        s.put("line", (asker == null ? "Asked" : "<@" + asker + "> asked") + " “" + what + "” " + days
                + " working day" + (days == 1 ? "" : "s") + " ago, no reply yet");
        items.saveCheck(item.id(), s, null, false);
        return Optional.of(false);
    }

    /** A Linear issue via tools0 {@code linear_get_issue}, as the owner. Empty: not checked. */
    private Optional<Boolean> checkLinear(Item item, Run run) {
        if (!run.offered(TOOLS0, LINEAR_GET)) {
            return Optional.empty(); // tools0 does not offer it (yet): no check, no guess
        }
        Optional<String> identity = run.identity(item.channelId(), item.ownerSlackId(), TOOLS0);
        if (identity.isEmpty()) {
            return Optional.empty();
        }
        JsonObject args = new JsonObject();
        args.addProperty("issue", item.ref());
        Optional<JsonObject> r = call(TOOLS0, LINEAR_GET, args, identity.get());
        if (r.isEmpty()) {
            return Optional.empty();
        }
        JsonObject i = r.get();
        String stateType = lower(str(i, "state_type"));
        boolean done = DONE_STATES.contains(stateType);
        LocalDate due = date(str(i, "due_date"));
        Instant updated = instant(str(i, "updated_at"));
        long idle = updated == null ? 0 : Math.max(0, ChronoUnit.DAYS.between(updated, clock.instant()));
        LocalDate today = today();
        Map<String, Object> s = new LinkedHashMap<>();
        String id = firstNonBlank(str(i, "identifier"), item.ref());
        String url = firstNonBlank(str(i, "url"), item.text("url"));
        s.put("identifier", id);
        s.put("title", str(i, "title"));
        s.put("url", url);
        s.put("status", str(i, "state"));
        s.put("state_type", stateType);
        s.put("days_idle", idle);
        boolean urgent = !done && due != null && !due.isAfter(today);
        boolean stale = !done && updated != null && idle >= STALE_DAYS;
        s.put("urgent", urgent);
        s.put("stale", stale);
        s.put("mention", mentionForEmail(item, str(i, "assignee_email")));
        s.put("line", link(url, id) + quoted(esc(str(i, "title"))) + " " + status(urgent, due, today, idle)
                + paren(esc(str(i, "state"))));
        items.saveCheck(item.id(), s, due, done);
        return Optional.of(done);
    }

    /** A Trello card via tools0 {@code trello_get_card}, as the owner. Empty: not checked. */
    private Optional<Boolean> checkTrello(Item item, Run run) {
        if (!run.offered(TOOLS0, TRELLO_GET)) {
            return Optional.empty();
        }
        Optional<String> identity = run.identity(item.channelId(), item.ownerSlackId(), TOOLS0);
        if (identity.isEmpty()) {
            return Optional.empty();
        }
        JsonObject args = new JsonObject();
        args.addProperty("card", item.ref());
        Optional<JsonObject> r = call(TOOLS0, TRELLO_GET, args, identity.get());
        if (r.isEmpty()) {
            return Optional.empty();
        }
        JsonObject c = r.get();
        String list = str(c, "list");
        boolean done = bool(c, "closed") || bool(c, "due_complete")
                || (list != null && lower(list).matches(".*\\b(done|complete|completed|shipped|closed)\\b.*"));
        LocalDate due = date(str(c, "due"));
        Instant active = instant(str(c, "last_activity"));
        long idle = active == null ? 0 : Math.max(0, ChronoUnit.DAYS.between(active, clock.instant()));
        LocalDate today = today();
        boolean urgent = !done && due != null && !due.isAfter(today);
        boolean stale = !done && active != null && idle >= STALE_DAYS;
        String url = firstNonBlank(str(c, "url"), item.ref());
        String title = firstNonBlank(str(c, "title"), "Trello card");
        String mention = item.ownerSlackId();
        if (c.get("member_emails") instanceof JsonArray emails) {
            for (JsonElement e : emails) {
                if (e.isJsonPrimitive()) {
                    String id = slackIdForEmail(item, e.getAsString());
                    if (id != null) {
                        mention = id;
                        break;
                    }
                }
            }
        }
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("title", title);
        s.put("url", url);
        s.put("status", list);
        s.put("days_idle", idle);
        s.put("urgent", urgent);
        s.put("stale", stale);
        s.put("mention", mention);
        s.put("line", link(url, "“" + title + "”") + " " + status(urgent, due, today, idle) + paren(esc(list)));
        items.saveCheck(item.id(), s, due, done);
        return Optional.of(done);
    }

    /**
     * A sales0 company via {@code due_follow_ups} as the owner (one call per owner and run), or
     * {@code company_details} when that list was cut off. Urgent while a follow-up is overdue or due today.
     */
    private Optional<Boolean> checkCompany(Item item, Run run) {
        if (!run.offered(SALES0, DUE_FOLLOW_UPS)) {
            return Optional.empty();
        }
        Optional<String> identity = run.identity(item.channelId(), item.ownerSlackId(), SALES0);
        if (identity.isEmpty()) {
            return Optional.empty();
        }
        Optional<JsonObject> due = run.followUps.computeIfAbsent(item.ownerSlackId(),
                k -> call(SALES0, DUE_FOLLOW_UPS, dueArgs(), identity.get()));
        if (due.isEmpty()) {
            return Optional.empty();
        }
        List<JsonObject> mine = new ArrayList<>();
        for (JsonObject f : followUps(due.get())) {
            if (item.ref().equals(companyId(f))) {
                mine.add(f);
            }
        }
        LocalDate today = today();
        if (mine.isEmpty() && bool(due.get(), "truncated") && run.offered(SALES0, COMPANY_DETAILS)) {
            JsonObject args = new JsonObject();
            try {
                args.addProperty("company_id", Long.parseLong(item.ref()));
            } catch (NumberFormatException e) {
                args.addProperty("name", item.ref());
            }
            Optional<JsonObject> details = call(SALES0, COMPANY_DETAILS, args, identity.get());
            if (details.isPresent() && details.get().get("open_follow_ups") instanceof JsonArray open) {
                for (JsonElement e : open) {
                    if (e instanceof JsonObject f) {
                        LocalDate d = date(str(f, "due_on"));
                        if (d != null && !d.isAfter(today)) {
                            if (!f.has("company") && str(details.get(), "name") != null) {
                                f.addProperty("company", str(details.get(), "name"));
                            }
                            mine.add(f);
                        }
                    }
                }
            }
        }
        Map<String, Object> s = new LinkedHashMap<>();
        if (mine.isEmpty()) {
            s.put("urgent", false);
            s.put("stale", false);
            items.saveCheck(item.id(), s, null, false);
            return Optional.of(false);
        }
        mine.sort((a, b) -> String.valueOf(str(a, "due_on")).compareTo(String.valueOf(str(b, "due_on"))));
        JsonObject f = mine.getFirst();
        LocalDate dueOn = date(str(f, "due_on"));
        String name = firstNonBlank(companyName(f), item.text("name"), "Company " + item.ref());
        String url = firstNonBlank(str(f, "url"), item.text("url"));
        String assignee = str(f, "assignee");
        String assigneeSlack = assignee == null ? null : slackIdForName(item, assignee);
        String kind = str(f, "kind");
        s.put("name", name);
        s.put("url", url);
        s.put("assignee", assignee);
        s.put("urgent", dueOn != null && !dueOn.isAfter(today));
        s.put("stale", false);
        s.put("mention", assigneeSlack != null ? assigneeSlack : item.ownerSlackId());
        s.put("line", link(url, name) + ": the follow-up" + (kind == null ? "" : " (" + esc(kind) + ")") + " "
                + (dueOn == null ? "is overdue" : dueOn.equals(today) ? "is due today" : "was due " + DAY.format(dueOn))
                + (assignee != null && assigneeSlack == null ? ", assigned to " + esc(assignee) : ""));
        items.saveCheck(item.id(), s, dueOn, false);
        return Optional.of(false);
    }

    private JsonObject dueArgs() {
        JsonObject args = new JsonObject();
        args.addProperty("to", today().plusDays(1).toString());
        args.addProperty("limit", 50);
        return args;
    }

    private static List<JsonObject> followUps(JsonObject due) {
        List<JsonObject> out = new ArrayList<>();
        for (String key : List.of("overdue", "due_today")) {
            if (due.get(key) instanceof JsonArray a) {
                for (JsonElement e : a) {
                    if (e instanceof JsonObject o) {
                        out.add(o);
                    }
                }
            }
        }
        return out;
    }

    private static String companyId(JsonObject f) {
        if (f.get("company_id") != null && f.get("company_id").isJsonPrimitive()) {
            return f.get("company_id").getAsString().replaceAll("\\.0$", "");
        }
        if (f.get("company") instanceof JsonObject c && c.get("id") != null && c.get("id").isJsonPrimitive()) {
            return c.get("id").getAsString();
        }
        return null;
    }

    private static String companyName(JsonObject f) {
        if (f.get("company") instanceof JsonObject c) {
            return str(c, "name");
        }
        return firstNonBlank(str(f, "company"), str(f, "company_name"), str(f, "who"));
    }

    /**
     * Adds the sales0 companies with overdue or due-today follow-ups that someone named in a channel thread. The list
     * is read once per run as a linked person with a sales0 role: an owner of a watched company, else one of the
     * newest authors of the last 14 days. Nobody linked: nothing discovered.
     */
    private int discoverCompanies(Run run) {
        if (!run.offered(SALES0, DUE_FOLLOW_UPS)) {
            return 0;
        }
        record Who(String channelId, String userId) {}
        List<Who> candidates = new ArrayList<>();
        for (Item i : items.openOfKind(TrackedItems.SALES0)) {
            candidates.add(new Who(i.channelId(), i.ownerSlackId()));
        }
        candidates.addAll(jdbc.sql("""
                SELECT channel_id, user_id FROM slack_message
                WHERE NOT noise AND user_id IS NOT NULL AND created_at >= ?
                GROUP BY channel_id, user_id ORDER BY max(ts::numeric) DESC LIMIT 5""")
                .param(OffsetDateTime.now(clock).minusDays(14))
                .query((rs, i) -> new Who(rs.getString(1), rs.getString(2))).list());
        for (Who w : candidates.stream().limit(8).toList()) {
            Optional<String> identity = run.identity(w.channelId(), w.userId(), SALES0);
            if (identity.isEmpty()) {
                continue;
            }
            Optional<JsonObject> due = run.followUps.computeIfAbsent(w.userId(),
                    k -> call(SALES0, DUE_FOLLOW_UPS, dueArgs(), identity.get()));
            if (due.isEmpty()) {
                return 0;
            }
            Map<String, String> names = new LinkedHashMap<>();
            Map<String, String> urls = new LinkedHashMap<>();
            for (JsonObject f : followUps(due.get())) {
                String id = companyId(f);
                String name = companyName(f);
                if (id != null && name != null) {
                    names.putIfAbsent(id, name);
                    if (str(f, "url") != null) {
                        urls.putIfAbsent(id, str(f, "url"));
                    }
                }
            }
            return items.trackCompanyMentions(names, urls);
        }
        return 0;
    }

    // ---------------------------------------------------------------- posting

    /**
     * Posts the urgent nudges: each open, recently checked, urgent Linear / Trello / sales0 item that may be nudged
     * (once a week, twice at most), as a reply in its original thread, mentioning the assignee or owner. Never in a
     * quiet or Off channel or a quiet thread. Call only in working hours.
     */
    public PostResult postUrgent() {
        Instant now = clock.instant();
        int posted = 0;
        int skipped = 0;
        Map<String, Integer> perChannel = new HashMap<>();
        for (String channel : items.channelsWithOpenItems()) {
            for (Item item : items.open(channel)) {
                if (!Set.of(TrackedItems.LINEAR, TrackedItems.TRELLO, TrackedItems.SALES0).contains(item.kind())
                        || !item.flag("urgent") || !fresh(item, now) || !eligible(item, now)
                        || item.text("line") == null) {
                    continue;
                }
                if (!canPostIn(item.channelId(), item.threadTs())
                        || perChannel.getOrDefault(channel, 0) >= URGENT_PER_CHANNEL) {
                    skipped++;
                    continue;
                }
                String text = nudgeText(item);
                try {
                    String ts = slack.postMessage(item.channelId(), item.threadTs(), text, null);
                    items.recordNudge(item.id());
                    record("nudge", item.channelId(), item.threadTs(), item.id(), 1, text, ts);
                    perChannel.merge(channel, 1, Integer::sum);
                    posted++;
                    log.info("nudge_posted item={} kind={} channel={}", item.id(), item.kind(), item.channelId());
                } catch (RuntimeException e) {
                    log.warn("nudge_post_failed item={} channel={} error={}", item.id(), item.channelId(),
                            e.toString());
                    skipped++;
                }
            }
        }
        return new PostResult(posted, skipped);
    }

    /** The thread nudge: "<@U123> SMA-12 “Fix login” has had no update for 9 days (In Progress). Still on?" */
    public static String nudgeText(Item item) {
        String mention = slackUserId(item.text("mention"));
        return (mention == null ? "" : "<@" + mention + "> ") + item.text("line") + ". Still on?";
    }

    /** Records a posted nudge or roundup (V12 {@code nudge_post}). */
    public void record(String kind, String channelId, String threadTs, Long itemId, int count, String text,
            String messageTs) {
        jdbc.sql("""
                INSERT INTO nudge_post (kind, channel_id, thread_ts, item_id, items, text, message_ts, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                .param(kind).param(channelId).param(threadTs).param(itemId).param(count).param(text).param(messageTs)
                .param(OffsetDateTime.now(clock)).update();
    }

    /** The nudges and roundups posted in these channels within {@code within}, newest first. */
    public Map<String, List<Sent>> sentSince(Collection<String> channelIds, Duration within) {
        Map<String, List<Sent>> out = new LinkedHashMap<>();
        if (channelIds == null || channelIds.isEmpty()) {
            return out;
        }
        jdbc.sql("""
                SELECT kind, channel_id, thread_ts, text, message_ts, items, created_at FROM nudge_post
                WHERE channel_id IN (:ids) AND created_at >= :from ORDER BY created_at DESC, id DESC""")
                .param("ids", List.copyOf(channelIds)).param("from", OffsetDateTime.now(clock).minus(within))
                .query((rs, i) -> new Sent(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getInt(6), rs.getObject(7, OffsetDateTime.class)))
                .list().forEach(s -> out.computeIfAbsent(s.channelId(), k -> new ArrayList<>()).add(s));
        return out;
    }

    /** Unasked (PROACTIVE) replies per channel within {@code within}, from the logged turns. */
    public Map<String, Long> unaskedRepliesSince(Collection<String> channelIds, Duration within) {
        Map<String, Long> out = new LinkedHashMap<>();
        if (channelIds == null || channelIds.isEmpty()) {
            return out;
        }
        jdbc.sql("""
                SELECT c.channel_id, count(*) FROM turn t JOIN conversation c ON c.id = t.conversation_id
                WHERE t.outcome = 'PROACTIVE' AND c.channel_id IN (:ids) AND t.created_at >= :from
                GROUP BY c.channel_id""")
                .param("ids", List.copyOf(channelIds)).param("from", OffsetDateTime.now(clock).minus(within))
                .query((rs, i) -> Map.entry(rs.getString(1), rs.getLong(2))).list()
                .forEach(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }

    // ---------------------------------------------------------------- people

    /** The Slack id linked to the Zer0 account with this email (same workspace when known), or the owner. */
    private String mentionForEmail(Item item, String email) {
        String id = slackIdForEmail(item, email);
        return id != null ? id : item.ownerSlackId();
    }

    private String slackIdForEmail(Item item, String email) {
        if (email == null || email.isBlank()) {
            return null;
        }
        String team = items.teamOf(item.channelId()).orElse(null);
        return jdbc.sql("""
                SELECT l.slack_user_id FROM slack_user_link l JOIN app_user u ON u.id = l.user_id
                WHERE lower(u.email) = lower(?) AND (CAST(? AS TEXT) IS NULL OR l.team_id = ?)
                ORDER BY l.created_at LIMIT 1""")
                .param(email.strip()).param(team).param(team).query(String.class).optional().orElse(null);
    }

    /**
     * The person in the item's thread whose Slack name is the sales0 assignee's (whole name or first name,
     * case-insensitive), or null: a name is never guessed beyond that.
     */
    private String slackIdForName(Item item, String name) {
        String want = lower(name.strip());
        String wantFirst = want.split("\\s+")[0];
        List<String> people = jdbc.sql("""
                SELECT DISTINCT user_id FROM slack_message
                WHERE channel_id = ? AND (ts = ? OR thread_ts = ?) AND NOT noise AND user_id IS NOT NULL""")
                .param(item.channelId()).param(item.threadTs()).param(item.threadTs()).query(String.class).list();
        String match = null;
        for (String id : people) {
            try {
                SlackApi.User u = slack.user(id);
                String have = u == null || u.name() == null ? "" : lower(u.name().strip());
                if (have.equals(want) || (!have.isEmpty() && have.split("\\s+")[0].equals(wantFirst))) {
                    if (match != null && !match.equals(id)) {
                        return null; // two people fit: no guess
                    }
                    match = id;
                }
            } catch (RuntimeException e) {
                log.debug("users.info failed for {}: {}", id, e.toString());
            }
        }
        return match;
    }

    // ---------------------------------------------------------------- text helpers

    private static String status(boolean urgent, LocalDate due, LocalDate today, long idle) {
        if (urgent) {
            return due.equals(today) ? "is due today" : "was due " + DAY.format(due);
        }
        return "has had no update for " + idle + " day" + (idle == 1 ? "" : "s");
    }

    /** Only a plain https URL is linked; the label (outside text) is always escaped. */
    private static String link(String url, String label) {
        String text = esc(label);
        return url == null || !SAFE_URL.matcher(url).matches() ? text : "<" + url + "|" + text + ">";
    }

    private static final java.util.regex.Pattern SAFE_URL = java.util.regex.Pattern.compile("^https://[^\\s<>|]+$");
    private static final java.util.regex.Pattern SLACK_USER_ID = java.util.regex.Pattern.compile("^[UW][A-Z0-9]{2,}$");

    /** Slack's control characters made literal in text from outside (a tool, a person). */
    static String esc(String text) {
        return text == null ? null : ReplyRenderer.escape(text);
    }

    private static String unescape(String text) {
        return text == null ? "" : text.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
    }

    /** A Slack user id fit to put in a mention, or null. */
    static String slackUserId(String id) {
        return id != null && SLACK_USER_ID.matcher(id).matches() ? id : null;
    }

    private static String quoted(String title) {
        return title == null || title.isBlank() ? "" : " “" + title.strip() + "”";
    }

    private static String paren(String s) {
        return s == null || s.isBlank() ? "" : " (" + s.strip() + ")";
    }

    static String str(JsonObject o, String key) {
        JsonElement e = o == null ? null : o.get(key);
        if (e == null || e.isJsonNull() || !e.isJsonPrimitive()) {
            return null;
        }
        String s = e.getAsString();
        return s.isBlank() ? null : s;
    }

    private static boolean bool(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() && e.getAsBoolean();
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    /** A date from "2026-12-09" or an ISO date-time (its day in Asia/Kolkata); null when neither. */
    static LocalDate date(String s) {
        if (s == null) {
            return null;
        }
        if (s.length() == 10) {
            try {
                return LocalDate.parse(s);
            } catch (DateTimeParseException e) {
                return null;
            }
        }
        Instant i = instant(s);
        return i == null ? null : i.atZone(ZONE).toLocalDate();
    }

    /** An instant from an ISO date-time with an offset or "Z"; null otherwise. */
    static Instant instant(String s) {
        if (s == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(s).toInstant();
        } catch (DateTimeParseException e) {
            try {
                return Instant.parse(s);
            } catch (DateTimeParseException e2) {
                return null;
            }
        }
    }
}
