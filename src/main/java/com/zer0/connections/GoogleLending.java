package com.zer0.connections;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What an agent may borrow from a person's Google connection held by Zer0 (SMA-190): the scopes offered on agent links
 * to the target {@code google}, and the Google OAuth scopes each maps to. A lent token is narrowed to exactly the
 * Google scopes of the granted Zer0 scopes.
 */
public final class GoogleLending {

    public static final String TARGET = "google";

    /** Zer0 scope → Google scope. Order = how they are shown. */
    public static final Map<String, String> GOOGLE_SCOPES;

    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("google:gmail.read", "https://www.googleapis.com/auth/gmail.readonly");
        m.put("google:gmail.modify", "https://www.googleapis.com/auth/gmail.modify");
        m.put("google:gmail.compose", "https://www.googleapis.com/auth/gmail.compose");
        m.put("google:gmail.settings", "https://www.googleapis.com/auth/gmail.settings.basic");
        m.put("google:drive.read", "https://www.googleapis.com/auth/drive.readonly");
        m.put("google:drive", "https://www.googleapis.com/auth/drive");
        m.put("google:sheets", "https://www.googleapis.com/auth/spreadsheets");
        m.put("google:calendar.read", "https://www.googleapis.com/auth/calendar.readonly");
        GOOGLE_SCOPES = java.util.Collections.unmodifiableMap(m);
    }

    public static final List<String> SCOPES = List.copyOf(GOOGLE_SCOPES.keySet());

    /** Scopes that read only; every other one changes something and needs the editor role on the calling agent. */
    private static final Set<String> READS = Set.of("google:gmail.read", "google:drive.read", "google:calendar.read");

    /** Plain words for the /me page. */
    public static final Map<String, String> LABELS = Map.of(
            "google:gmail.read", "read your Gmail",
            "google:gmail.modify", "change your Gmail (labels, read state, archive)",
            "google:gmail.compose", "draft and send email as you",
            "google:gmail.settings", "change your Gmail settings",
            "google:drive.read", "read your Drive",
            "google:drive", "change files in your Drive",
            "google:sheets", "change your Sheets",
            "google:calendar.read", "read your Calendar");

    private GoogleLending() {}

    public static boolean needsEditor(String scope) {
        return !READS.contains(scope);
    }

    /** The Google scope URLs for these Zer0 scopes (unknown ones are skipped). */
    public static Set<String> googleScopes(Iterable<String> zer0Scopes) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : zer0Scopes) {
            String g = GOOGLE_SCOPES.get(s);
            if (g != null) {
                out.add(g);
            }
        }
        return out;
    }
}
