package com.zer0.web;

import com.zer0.agent.ModelSettings;
import com.zer0.identity.Directory;
import com.zer0.identity.WebSessions;
import jakarta.servlet.http.HttpServletRequest;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The models page (spec/slack-teammate.md › "Model choice"): the default model for everything, the optional reasoning
 * model for multi-step work, after how many tool rounds a session switches to it, and each model's price. Only
 * claude-haiku-5-5, claude-sonnet-5-5 and claude-opus-5-5 are offered; anything else is refused. Zer0 operators only
 * (spec/architecture.md); CSRF on every POST; every change is logged by {@link ModelSettings} with
 * {@code zer0:<user id>}.
 */
@RestController
public class ModelsPageController {

    static final String PAGE = "/admin/models";
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'");
    private static final Map<String, String> MESSAGES = Map.of(
            "saved", "Saved. The next answer uses it.",
            "unchanged", "Nothing changed.",
            "bad-input", "Some values were not valid; nothing was saved.");
    private static final Map<String, String> LABELS = Map.of(
            ModelSettings.HAIKU, "Claude Haiku 5.5",
            ModelSettings.SONNET, "Claude Sonnet 5.5",
            ModelSettings.OPUS, "Claude Opus 5.5");

    private final WebAuth auth;
    private final Directory directory;
    private final ModelSettings settings;

    public ModelsPageController(WebAuth auth, Directory directory, ModelSettings settings) {
        this.auth = auth;
        this.directory = directory;
        this.settings = settings;
    }

    /** Zer0 operators only: tenant owners and admins do not choose Zer0's model. */
    private boolean allowed(WebSessions.Session session) {
        return auth.operator(session);
    }

    private Optional<ResponseEntity<String>> refuse(WebSessions.Session session) {
        if (!allowed(session)) {
            return Optional.of(Html.page(HttpStatus.FORBIDDEN, "Not allowed", "<p>You are not an admin here.</p>",
                    Html.nav(auth.managesAny(session))));
        }
        return Optional.empty();
    }

    @GetMapping(PAGE)
    public ResponseEntity<String> page(@RequestParam(name = "msg", required = false) String msg,
            HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty()) {
            return Html.redirect(WebAuth.loginFor(request));
        }
        var refused = refuse(session.get());
        if (refused.isPresent()) {
            return refused.get();
        }
        settings.refresh();
        ModelSettings.Snapshot now = settings.current();
        Map<String, ModelSettings.Stored> stored = settings.stored();
        StringBuilder b = new StringBuilder();
        String text = msg == null ? null : MESSAGES.get(msg);
        if (text != null) {
            b.append("<p class=\"note\"><b>").append(Html.e(text)).append("</b></p>");
        }
        b.append("<p class=\"note\">The default model does everything: answers, deciding whether a message is for "
                + "Zer0, and background work. The reasoning model takes over an answer after a few rounds of tool "
                + "calls (multi-step work). Anthropic models only, through router0. ZER0_LLM_MODEL only sets the "
                + "starting default (now ").append(Html.e(settings.envDefault())).append(").</p>");

        b.append("<form method=\"post\" action=\"").append(PAGE).append("\">").append(Html.csrf(session.get()))
                .append("<table><tr><th>Setting</th><th>Value</th><th>Changed by</th></tr>");
        row(b, "Default model", select(ModelSettings.KEY_DEFAULT, now.defaultModel(), false),
                stored.get(ModelSettings.KEY_DEFAULT));
        row(b, "Reasoning model", select(ModelSettings.KEY_REASONING,
                ModelSettings.valueOf(now, ModelSettings.KEY_REASONING), true), stored.get(ModelSettings.KEY_REASONING));
        row(b, "Switch to the reasoning model after this many tool rounds",
                "<input type=\"number\" min=\"0\" max=\"" + ModelSettings.MAX_ESCALATE_AFTER_ROUNDS + "\" name=\""
                        + ModelSettings.KEY_ESCALATE + "\" value=\"" + now.escalateAfterRounds() + "\">",
                stored.get(ModelSettings.KEY_ESCALATE));
        b.append("</table><h2>Prices</h2><p class=\"note\">USD per million tokens, used for the cost of every turn "
                + "and the monthly cap.</p><table><tr><th>Model</th><th>Input</th><th>Output</th><th>Changed by</th>"
                + "</tr>");
        for (String m : ModelSettings.MODELS) {
            String in = ModelSettings.priceKey(m, "in");
            String out = ModelSettings.priceKey(m, "out");
            ModelSettings.Stored last = later(stored.get(in), stored.get(out));
            b.append("<tr><td>").append(Html.e(LABELS.get(m))).append(" <span class=\"note\">").append(Html.e(m))
                    .append("</span></td><td>").append(price(in, ModelSettings.valueOf(now, in))).append("</td><td>")
                    .append(price(out, ModelSettings.valueOf(now, out))).append("</td><td>").append(changed(last))
                    .append("</td></tr>");
        }
        b.append("</table><p><button>Save</button></p></form>");
        return Html.page(HttpStatus.OK, "Models", b.toString(), Html.nav(true));
    }

    private void row(StringBuilder b, String label, String input, ModelSettings.Stored stored) {
        b.append("<tr><td>").append(Html.e(label)).append("</td><td>").append(input).append("</td><td>")
                .append(changed(stored)).append("</td></tr>");
    }

    private static String select(String name, String current, boolean withNone) {
        StringBuilder s = new StringBuilder("<select name=\"").append(Html.e(name)).append("\">");
        List<String> options = new java.util.ArrayList<>(ModelSettings.MODELS);
        if (withNone) {
            options.add(ModelSettings.NONE);
        }
        if (current != null && !options.contains(current)) {
            // A starting default from ZER0_LLM_MODEL that is not on the list: shown, but it cannot be chosen again.
            options.add(0, current);
        }
        for (String o : options) {
            String label = ModelSettings.NONE.equals(o) ? "None (never switch)" : LABELS.getOrDefault(o, o);
            s.append("<option value=\"").append(Html.e(o)).append("\"").append(o.equals(current) ? " selected" : "")
                    .append(">").append(Html.e(label)).append("</option>");
        }
        return s.append("</select>").toString();
    }

    private static String price(String name, String value) {
        return "<input type=\"text\" inputmode=\"decimal\" size=\"8\" name=\"" + Html.e(name) + "\" value=\""
                + Html.e(value) + "\">";
    }

    private static ModelSettings.Stored later(ModelSettings.Stored a, ModelSettings.Stored b) {
        if (a == null || a.updatedAt() == null) {
            return b;
        }
        if (b == null || b.updatedAt() == null) {
            return a;
        }
        return b.updatedAt().isAfter(a.updatedAt()) ? b : a;
    }

    /** "-" when never changed; else who (a Zer0 user's email) and when. */
    private String changed(ModelSettings.Stored s) {
        if (s == null) {
            return "<span class=\"note\">- (default)</span>";
        }
        String by = s.updatedBy() == null ? "-" : s.updatedBy();
        if (by.startsWith("zer0:")) {
            String id = by.substring("zer0:".length());
            by = directory.user(id).map(Directory.AppUser::email).orElse(by);
        }
        return Html.e(by) + "<br><span class=\"note\">"
                + (s.updatedAt() == null ? "" : Html.e(WHEN.format(s.updatedAt().atZoneSameInstant(ZoneOffset.UTC))))
                + "</span>";
    }

    @PostMapping(PAGE)
    public ResponseEntity<String> change(@RequestParam MultiValueMap<String, String> form, HttpServletRequest request) {
        var session = auth.session(request);
        if (session.isEmpty() || !WebSessions.csrfValid(session.get(), form.getFirst(WebSessions.CSRF_FIELD))) {
            return Html.page(HttpStatus.FORBIDDEN, "Not allowed",
                    "<p class=\"err\">Your session or this form has expired. Go back, reload and try again.</p>");
        }
        var refused = refuse(session.get());
        if (refused.isPresent()) {
            return refused.get();
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String key : ModelSettings.keys()) {
            if (form.containsKey(key)) {
                values.put(key, form.getFirst(key));
            }
        }
        List<String> changed;
        try {
            changed = settings.update(values, "zer0:" + session.get().user().id());
        } catch (IllegalArgumentException e) {
            return back("bad-input");
        }
        return back(changed.isEmpty() ? "unchanged" : "saved");
    }

    private static ResponseEntity<String> back(String msg) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(java.net.URI.create(PAGE + "?msg=" + msg))
                .body("");
    }
}
