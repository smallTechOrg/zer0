package com.zer0.connections;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Zer0's GitHub App (SMA-202), bound from {@code zer0.github.*}:
 * <ul>
 *   <li>{@code appId} ZER0_GITHUB_APP_ID, {@code slug} ZER0_GITHUB_APP_SLUG (the app's URL name, for the install
 *   link);</li>
 *   <li>{@code privateKey} ZER0_GITHUB_APP_KEY: the app's private key (PEM, PKCS#1 or PKCS#8), a secret;</li>
 *   <li>{@code clientId} ZER0_GITHUB_CLIENT_ID and {@code clientSecret} ZER0_GITHUB_CLIENT_SECRET (a secret): the
 *   app's OAuth client, used once per connect to check that the admin who installed the app can see the
 *   installation;</li>
 *   <li>{@code apiUrl} / {@code webUrl}: https://api.github.com and https://github.com (tests point them at a
 *   fake).</li>
 * </ul>
 * Any of the first five unset = GitHub is not offered (the connections page says what is missing).
 */
@ConfigurationProperties(prefix = "zer0.github")
public record GitHubSettings(String appId, String slug, String privateKey, String clientId, String clientSecret,
        String apiUrl, String webUrl) {

    public String api() {
        return blank(apiUrl) ? "https://api.github.com" : apiUrl.replaceAll("/+$", "");
    }

    public String web() {
        return blank(webUrl) ? "https://github.com" : webUrl.replaceAll("/+$", "");
    }

    /** The settings that are missing, by environment variable name; empty when GitHub can be connected. */
    public java.util.List<String> missing() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (blank(appId)) {
            out.add("ZER0_GITHUB_APP_ID");
        }
        if (blank(slug)) {
            out.add("ZER0_GITHUB_APP_SLUG");
        }
        if (blank(privateKey)) {
            out.add("ZER0_GITHUB_APP_KEY");
        }
        if (blank(clientId)) {
            out.add("ZER0_GITHUB_CLIENT_ID");
        }
        if (blank(clientSecret)) {
            out.add("ZER0_GITHUB_CLIENT_SECRET");
        }
        return out;
    }

    public boolean configured() {
        return missing().isEmpty();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
