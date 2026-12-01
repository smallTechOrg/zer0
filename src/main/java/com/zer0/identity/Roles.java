package com.zer0.identity;

import java.util.List;
import java.util.Locale;

/** The two role ladders of the contract: per agent (viewer &lt; editor &lt; admin) and per tenant. */
public final class Roles {

    public static final List<String> AGENT_ROLES = List.of("viewer", "editor", "admin");
    public static final List<String> TENANT_ROLES = List.of("member", "admin", "owner");

    private Roles() {}

    /** The rank of an agent role (viewer 1, editor 2, admin 3); 0 for none or anything unknown. */
    public static int agentRank(String role) {
        return role == null ? 0 : AGENT_ROLES.indexOf(role) + 1;
    }

    public static boolean atLeast(String role, String needed) {
        return agentRank(role) > 0 && agentRank(role) >= agentRank(needed);
    }

    public static boolean validAgentRole(String role) {
        return AGENT_ROLES.contains(role);
    }

    public static boolean validTenantRole(String role) {
        return TENANT_ROLES.contains(role);
    }

    /** owner and admin manage the tenant. */
    public static boolean manages(String tenantRole) {
        return "owner".equals(tenantRole) || "admin".equals(tenantRole);
    }

    public static boolean validSlug(String slug) {
        return slug != null && slug.matches("[a-z0-9][a-z0-9-]{1,30}");
    }

    public static boolean validAgentName(String name) {
        return name != null && name.matches("[a-z0-9][a-z0-9_-]{0,30}");
    }

    public static String lower(String s) {
        return s == null ? null : s.strip().toLowerCase(Locale.ROOT);
    }
}
