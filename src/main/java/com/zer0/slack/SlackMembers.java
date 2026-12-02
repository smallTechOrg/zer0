package com.zer0.slack;

import com.zer0.identity.Directory;
import com.zer0.identity.Roles;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Links every member of a tenant's Slack workspace to their Zer0 account in one go, for a tenant owner (instead of
 * each person following the one-time link Zer0 sends). A member is linked when the Slack profile checks out as in
 * {@link AskerAccess}: a person (not a bot or Slackbot), not deleted, not a guest or Slack Connect user, in the bot's
 * own workspace, with a profile email in the tenant's auto-join domain that an admin has not removed from the tenant.
 *
 * <p>The Zer0 account is the one with that email (a new one, not signed in yet, when there is none). Someone who is
 * not a member of the tenant joins as a member with the tenant's default agent roles (and any roles pre-assigned to
 * their email), like a domain auto-join; existing members keep their roles. An existing Slack link is never changed.
 * Safe to run again, e.g. when people join the workspace.
 */
@Component
public class SlackMembers {

    private static final Logger log = LoggerFactory.getLogger(SlackMembers.class);

    public enum Result {
        LINKED("linked to their Zer0 account"),
        CREATED("new Zer0 account, joined with the default roles, linked"),
        JOINED("joined with the default roles, linked"),
        ALREADY_LINKED("already linked"),
        LINKED_ELSEWHERE("already linked to another Zer0 account (left as it is)"),
        BOT("bot or app"),
        DELETED("deactivated"),
        GUEST("guest or Slack Connect user"),
        OTHER_WORKSPACE("from another workspace"),
        NO_EMAIL("no email in the Slack profile"),
        OUTSIDE_DOMAIN("email outside the organisation's domain"),
        REMOVED("removed from the organisation by an admin"),
        FAILED("could not be linked (see the logs)");

        private final String text;

        Result(String text) {
            this.text = text;
        }

        public String text() {
            return text;
        }

        /** True when the person is linked now (whether by this run or before). */
        public boolean linked() {
            return this == LINKED || this == CREATED || this == JOINED || this == ALREADY_LINKED;
        }
    }

    /** What happened to one Slack user; {@code userId} is the Zer0 user they are linked to, if any. */
    public record Outcome(String slackUserId, String name, String email, Result result, String userId) {}

    /** The whole run: the workspace and one outcome per Slack user. */
    public record Report(String teamId, List<Outcome> outcomes) {

        public Map<Result, Integer> counts() {
            Map<Result, Integer> out = new EnumMap<>(Result.class);
            outcomes.forEach(o -> out.merge(o.result(), 1, Integer::sum));
            return out;
        }
    }

    /** The run could not start (no workspace, workspace of another tenant, Slack not reachable). */
    public static class NotPossible extends RuntimeException {
        public NotPossible(String message) {
            super(message);
        }
    }

    private final Directory directory;
    private final SlackApi slack;

    public SlackMembers(Directory directory, SlackApi slack) {
        this.directory = directory;
        this.slack = slack;
    }

    /** Links every eligible member of the bot's workspace, which must be the tenant's workspace. */
    public Report linkAll(String tenant) {
        String team;
        List<SlackApi.User> users;
        try {
            team = slack.botTeamId();
            if (team == null || !directory.workspaceTenant(team).map(tenant::equals).orElse(false)) {
                throw new NotPossible("Zer0's Slack workspace is not linked to this organisation (yet): ask Zer0 "
                        + "something in Slack first.");
            }
            users = slack.workspaceUsers();
        } catch (SlackApi.SlackException e) {
            throw new NotPossible("Slack did not answer: " + e.code());
        }
        String domain = directory.tenant(tenant).map(Directory.Tenant::googleDomain).orElse(null);
        List<Outcome> outcomes = new ArrayList<>();
        for (SlackApi.User u : users) {
            Result result;
            String userId = null;
            String email = u.email() == null || !u.email().contains("@") ? null : u.email().strip();
            try {
                Result skipped = skip(u, team, email, domain, tenant);
                if (skipped != null) {
                    result = skipped;
                } else {
                    Linked linked = link(tenant, team, u, email);
                    result = linked.result();
                    userId = linked.userId();
                }
            } catch (RuntimeException e) {
                log.warn("Slack members: {} in {} not linked: {}", u.id(), team, e.getClass().getSimpleName());
                result = Result.FAILED;
            }
            outcomes.add(new Outcome(u.id(), u.name(), email, result, userId));
        }
        Report report = new Report(team, outcomes);
        log.info("Slack members of {} for tenant {}: {}", team, tenant, report.counts());
        return report;
    }

    private record Linked(Result result, String userId) {}

    /** Why this Slack user is not linked, or null when they are eligible. */
    private Result skip(SlackApi.User u, String team, String email, String domain, String tenant) {
        if (u.bot()) {
            return Result.BOT;
        }
        if (u.deleted()) {
            return Result.DELETED;
        }
        if (u.guest()) {
            return Result.GUEST;
        }
        if (!team.equals(u.teamId())) {
            return Result.OTHER_WORKSPACE;
        }
        if (email == null) {
            return Result.NO_EMAIL;
        }
        if (domain == null || !Roles.lower(email).endsWith("@" + domain)) {
            return Result.OUTSIDE_DOMAIN;
        }
        if (directory.removedEmail(tenant, email)) {
            return Result.REMOVED;
        }
        return null;
    }

    private Linked link(String tenant, String team, SlackApi.User u, String email) {
        Optional<Directory.AppUser> existing = directory.userByEmail(email);
        Optional<String> linkedTo = directory.linkedUser(team, u.id());
        if (linkedTo.isPresent()) {
            boolean same = existing.isPresent() && existing.get().id().equals(linkedTo.get());
            return new Linked(same ? Result.ALREADY_LINKED : Result.LINKED_ELSEWHERE, linkedTo.get());
        }
        Result result = Result.LINKED;
        Directory.AppUser user;
        if (existing.isPresent()) {
            user = existing.get();
        } else {
            user = directory.createUser(null, email, u.name(), null);
            result = Result.CREATED;
        }
        if (directory.join(tenant, user.id(), "member") && result == Result.LINKED) {
            result = Result.JOINED;
        }
        String now = directory.linkSlackUser(team, u.id(), user.id());
        if (!now.equals(user.id())) {
            return new Linked(Result.LINKED_ELSEWHERE, now);
        }
        log.info("Slack members: {} in {} linked to Zer0 user {} ({})", u.id(), team, user.id(), result);
        return new Linked(result, user.id());
    }
}
