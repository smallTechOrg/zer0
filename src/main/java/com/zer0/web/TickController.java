package com.zer0.web;

import com.zer0.config.Zer0Properties;
import com.zer0.identity.Secrets;
import com.zer0.memory.BackgroundBudget;
import com.zer0.memory.ChannelBriefs;
import com.zer0.memory.ChannelMessages;
import com.zer0.proactive.Nudges;
import com.zer0.proactive.Roundups;
import com.zer0.proactive.TrackedItems;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
 * order: the retention purge, brief refreshes within the background budget, then (Phase 9) the watched items: new
 * references and asks are tracked, and in working hours (Mon–Fri 09:30–19:00 Asia/Kolkata) the items are checked,
 * urgent nudges posted in their threads and due roundups posted at a lull. Each step checks the background budget first
 * (a cap of 0 turns background work, nudges included, off). Answers 200 with counts. One tick at a time: a tick that
 * arrives while another runs answers 200 with {@code "skipped": "busy"}.
 */
@RestController
public class TickController {

    private static final Logger log = LoggerFactory.getLogger(TickController.class);
    private static final String BEARER = "Bearer ";

    private final Zer0Properties.Memory settings;
    private final ChannelMessages messages;
    private final ChannelBriefs briefs;
    private final BackgroundBudget budget;
    private final TrackedItems items;
    private final Nudges nudges;
    private final Roundups roundups;
    private final java.util.concurrent.locks.ReentrantLock running = new java.util.concurrent.locks.ReentrantLock();

    /** Phase 8 only: purge and briefs (no watched items). */
    public TickController(Zer0Properties props, ChannelMessages messages, ChannelBriefs briefs,
            BackgroundBudget budget) {
        this(props, messages, briefs, budget, null, null, null);
    }

    @Autowired
    public TickController(Zer0Properties props, ChannelMessages messages, ChannelBriefs briefs,
            BackgroundBudget budget, TrackedItems items, Nudges nudges, Roundups roundups) {
        this.settings = props.memory();
        this.messages = messages;
        this.briefs = briefs;
        this.budget = budget;
        this.items = items;
        this.nudges = nudges;
        this.roundups = roundups;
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
            proactive(out);
            out.put("backgroundSpentUsd", budget.spentThisMonth().toPlainString());
            out.put("backgroundBudgetUsd", budget.cap().toPlainString());
            long ms = (System.nanoTime() - start) / 1_000_000;
            out.put("durationMs", ms);
            log.info("tick purged={} channel_briefs={} dm_briefs={} failures={} budget_reached={} proactive={} "
                    + "nudges={} roundups={} duration_ms={}", purged, r.channels(), r.dms(), r.failed(),
                    out.get("backgroundBudgetReached"), out.get("proactive"), out.get("nudges"), out.get("roundups"), ms);
            return ResponseEntity.ok(out);
        } finally {
            running.unlock();
        }
    }

    /**
     * Phase 9 steps, after the briefs: track references and asks, then in working hours check items, post urgent
     * nudges and due roundups. {@code proactive} says what ran: "done", "outside working hours", "budget" (the
     * background budget is spent or 0), "error" or "off" (not wired).
     */
    private void proactive(Map<String, Object> out) {
        if (items == null || nudges == null || roundups == null) {
            out.put("proactive", "off");
            return;
        }
        try {
            if (!budget.canSpend()) {
                out.put("proactive", "budget");
                return;
            }
            out.put("trackedRefs", items.scanMessages());
            out.put("trackedAsks", items.trackAsks());
            if (!nudges.workingHours()) {
                out.put("proactive", "outside working hours");
                return;
            }
            Nudges.CheckResult c = budget.canSpend() ? nudges.checkItems() : new Nudges.CheckResult(0, 0, 0, 0);
            out.put("itemsChecked", c.checked());
            out.put("itemsSkipped", c.skipped());
            out.put("itemsClosed", c.closed());
            out.put("companiesTracked", c.discovered());
            out.put("nudges", budget.canSpend() ? nudges.postUrgent().posted() : 0);
            out.put("roundups", budget.canSpend() ? roundups.postDue().posted() : 0);
            out.put("proactive", "done");
        } catch (RuntimeException e) {
            log.warn("tick_proactive_failed error={}", e.toString());
            out.put("proactive", "error");
        }
    }
}
