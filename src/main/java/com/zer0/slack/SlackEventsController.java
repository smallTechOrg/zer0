package com.zer0.slack;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zer0.config.Zer0Properties;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slack's Events API and interactivity over HTTP, as in tools0. Every request is verified against the signing secret
 * on its raw bytes before anything is parsed (401 otherwise). Because Cloud Run freezes CPU after a response, a
 * request is held open until its work is done (at most ZER0_SLACK_HOLD_OPEN_SECONDS) and then answered 200. Slack
 * retries after three seconds; a retry of an event this instance already accepted is answered at once and not run
 * again. The held request keeps working after Slack has hung up, so the reply is still posted.
 */
@RestController
public class SlackEventsController {

    private static final Logger log = LoggerFactory.getLogger(SlackEventsController.class);
    private static final int MAX_BODY_BYTES = 1_000_000;
    private static final int SEEN_EVENTS = 10_000;

    private final Zer0Properties props;
    private final SlackHandler handler;
    private final Clock clock;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Boolean> seen = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > SEEN_EVENTS;
        }
    });

    @org.springframework.beans.factory.annotation.Autowired
    public SlackEventsController(Zer0Properties props, SlackHandler handler) {
        this(props, handler, Clock.systemUTC());
    }

    SlackEventsController(Zer0Properties props, SlackHandler handler, Clock clock) {
        this.props = props;
        this.handler = handler;
        this.clock = clock;
    }

    @PostMapping("/slack/events")
    public ResponseEntity<String> events(HttpServletRequest request) throws IOException {
        byte[] body = verified(request);
        if (body == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        JsonObject envelope = parse(new String(body, StandardCharsets.UTF_8));
        String type = SlackHandler.text(envelope, "type");
        if ("url_verification".equals(type)) {
            String challenge = SlackHandler.text(envelope, "challenge");
            return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(challenge == null ? "" : challenge);
        }
        if ("event_callback".equals(type)) {
            String eventId = SlackHandler.text(envelope, "event_id");
            boolean first = eventId == null || seen.put(eventId, Boolean.TRUE) == null;
            if (first) {
                hold(() -> handler.event(envelope));
            }
        }
        return ResponseEntity.ok().build();
    }

    @PostMapping("/slack/interactions")
    public ResponseEntity<String> interactions(HttpServletRequest request) throws IOException {
        byte[] body = verified(request);
        if (body == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        String json = payloadField(new String(body, StandardCharsets.UTF_8));
        if (json != null) {
            JsonObject payload = parse(json);
            hold(() -> handler.interaction(payload));
        }
        return ResponseEntity.ok().build();
    }

    /** Runs the work on a virtual thread and waits for it, at most the hold-open time (it then carries on). */
    private void hold(Runnable work) {
        CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
            try {
                work.run();
            } catch (RuntimeException e) {
                log.warn("Slack request could not be handled: {}", e.toString());
            }
        }, executor);
        try {
            future.get(props.slack().holdOpen().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            log.info("Slack request still being worked on after {} s; answering 200", props.slack().holdOpen().toSeconds());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            log.warn("Slack request could not be handled: {}", e.getCause() == null ? e : e.getCause().toString());
        }
    }

    /** The raw body when the request is correctly signed and recent; null otherwise. */
    private byte[] verified(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            return null;
        }
        boolean ok = SlackSignature.valid(props.slack().signingSecret(),
                request.getHeader(SlackSignature.TIMESTAMP_HEADER), request.getHeader(SlackSignature.SIGNATURE_HEADER),
                body, clock.instant());
        if (!ok) {
            log.info("Slack request rejected: signature or timestamp not valid");
            return null;
        }
        return body;
    }

    static String payloadField(String form) {
        for (String pair : form.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals("payload")) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static JsonObject parse(String json) {
        try {
            JsonElement parsed = JsonParser.parseString(json);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
        } catch (RuntimeException e) {
            return new JsonObject();
        }
    }
}
