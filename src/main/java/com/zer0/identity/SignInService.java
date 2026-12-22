package com.zer0.identity;

import com.zer0.config.Zer0Properties;
import com.zer0.identity.Directory.AppUser;
import com.zer0.identity.GoogleSignIn.GoogleIdentity;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * What a Google sign-in does to the directory: find or create the person (by Google sub, else by email for a row
 * made from an invite or Slack), accept their pending invites, auto-join tenants whose domain is their Google
 * hosted domain, and make a ZER0_BOOTSTRAP_OWNERS email owner of the default tenant while it has never had one.
 */
@Service
public class SignInService {

    private static final Logger log = LoggerFactory.getLogger(SignInService.class);

    public static class SignInRefused extends RuntimeException {
        public SignInRefused(String message) {
            super(message);
        }
    }

    private final Directory directory;
    private final Zer0Properties.Identity settings;
    private final Delegations delegations;

    public SignInService(Directory directory, Zer0Properties props, Delegations delegations) {
        this.directory = directory;
        this.delegations = delegations;
        this.settings = props.identity();
    }

    @Transactional
    public AppUser signIn(GoogleIdentity google) {
        if (!google.emailVerified()) {
            throw new SignInRefused("Your Google account's email address is not verified.");
        }
        if (google.sub() == null || google.sub().isBlank()) {
            throw new SignInRefused("Google did not identify the account.");
        }
        String email = google.email().strip();
        boolean first;
        AppUser user;
        Optional<AppUser> bySub = directory.userBySub(google.sub());
        if (bySub.isPresent()) {
            user = bySub.get();
            first = false;
            Optional<AppUser> holder = directory.userByEmail(email);
            if (holder.isPresent() && !holder.get().id().equals(user.id())) {
                // The new address belongs to another row: keep the old one rather than merge people.
                log.warn("Sign-in: email of user {} changed to one already in use; keeping the old address", user.id());
                email = user.email();
            }
        } else {
            Optional<AppUser> byEmail = directory.userByEmail(email);
            if (byEmail.isPresent() && byEmail.get().googleSub() != null) {
                throw new SignInRefused("This email address is already linked to a different Google account. "
                        + "Ask a Zer0 admin.");
            }
            user = byEmail.orElseGet(() -> directory.createUser(null, google.email(), google.name(), google.picture()));
            first = true;
        }
        directory.recordLogin(user.id(), google.sub(), email, google.name(), google.picture());
        // Pending invites are never applied by signing in: the person accepts (or declines) each one on My access.
        // Domain auto-join happens at the first sign-in only, so someone an admin removed stays removed.
        String hd = Roles.lower(google.hd());
        if (first && hd != null && !hd.isBlank() && Roles.lower(email).endsWith("@" + hd)) {
            for (Directory.Tenant t : directory.tenantsByDomain(hd)) {
                if (directory.join(t.slug(), user.id(), "member")) {
                    log.info("Sign-in: user {} joined tenant {} by domain", user.id(), t.slug());
                }
            }
        }
        String tenant = settings.tenant();
        // Only while the default tenant has never had an owner: once claimed, owners manage owners.
        if (settings.bootstrapOwnerEmails().contains(Roles.lower(email)) && !directory.hadOwner(tenant)) {
            directory.ensureTenant(tenant);
            if (!directory.join(tenant, user.id(), "owner")) {
                directory.setTenantRole(tenant, user.id(), "owner");
            }
            log.info("Sign-in: user {} is an owner of {} (ZER0_BOOTSTRAP_OWNERS)", user.id(), tenant);
        }
        log.info("Sign-in: user {} first={}", user.id(), first);
        return directory.user(user.id()).orElseThrow();
    }

    /**
     * "Sign out everywhere" (Zer0's /logout): besides ending Zer0's own session (the caller does that), every
     * delegation an agent holds for this person stops working at once (contract v1.1 C.2).
     */
    public void signOutEverywhere(String userId) {
        int n = delegations.revokeAll(userId);
        log.info("Sign-out: user {} signed out everywhere; {} delegation(s) revoked", userId, n);
    }
}
