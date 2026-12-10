package com.zer0.web;

import com.zer0.config.Zer0Properties;
import com.zer0.identity.Secrets;
import com.zer0.memory.BackgroundBudget;
import com.zer0.memory.ChannelBriefs;
import com.zer0.memory.ChannelMessages;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /internal/tick} (spec/architecture.md › "Endpoints and settings"): called every 15 minutes by the Cloud
 * Scheduler job {@code zer0-tick} with {@code Authorization: Bearer <ZER0_TICK_TOKEN>} (compared in constant time).
 * An empty ZER0_TICK_TOKEN disables the endpoint (404); a missing or wrong bearer gets 401. Runs the due work in
 * order: the retention purge, then brief refreshes within the background budget. Answers 200 with counts. One tick
 * at a time: a tick that arrives while another runs answers 200 with {@code "skipped": "busy"}.
 */
@RestController
public class TickController {

    private static final Logger log = LoggerFactory.getLogger(TickController.class);
    private static final String BEARER = "Bearer ";

    private final Zer0Properties.Memory settings;
    private final ChannelMessages messages;
    private final ChannelBriefs briefs;
    private final BackgroundBudget budget;
    private final java.util.concurrent.locks.ReentrantLock running = new java.util.concurrent.locks.ReentrantLock();

    public TickController(Zer0Properties props, ChannelMessages messages, ChannelBriefs briefs,
            BackgroundBudget budget) {
        this.settings = props.memory();
        this.messages = messages;
        this.briefs = briefs;
        this.budget = budget;
    }

    @PostMapping(path = "/internal/tick", produces = "application/json")
    public ResponseEntity<Map<String, Object>> tick(
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        if (!settings.tickEnabled()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "not_found"));
        }
        if (authorization == null || !authorization.startsWith(BEARER)
                || !Secrets.equal(settings.tickToken().strip(), authorization.substring(BEARER.length()).strip())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                    .body(Map.of("error", "unauthorized"));
        }
        if (!running.tryLock()) {
            return ResponseEntity.ok(Map.of("skipped", "busy"));
        }
        try {
            long start = System.nanoTime();
            Map<String, Object> out = new LinkedHashMap<>();
            int purged = messages.purgeOlderThan(settings.retentionDays());
            out.put("purged", purged);
            ChannelBriefs.RefreshResult r = briefs.refreshDue();
            out.put("channelBriefs", r.channels());
            out.put("dmBriefs", r.dms());
            out.put("briefFailures", r.failed());
            out.put("backgroundBudgetReached", r.budgetReached() || !budget.canSpend());
            out.put("backgroundSpentUsd", budget.spentThisMonth().toPlainString());
            out.put("backgroundBudgetUsd", budget.cap().toPlainString());
            long ms = (System.nanoTime() - start) / 1_000_000;
            out.put("durationMs", ms);
            log.info("tick purged={} channel_briefs={} dm_briefs={} failures={} budget_reached={} duration_ms={}",
                    purged, r.channels(), r.dms(), r.failed(), out.get("backgroundBudgetReached"), ms);
            return ResponseEntity.ok(out);
        } finally {
            running.unlock();
        }
    }
}
