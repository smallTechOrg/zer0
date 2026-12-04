# Identity

Zer0 is the identity hub of the Zer0 agents. The first part of this document is the contract the agents are
built against, copied unchanged (headings one level down); the second part is how Zer0 implements it.

---

## Zer0 identity contract (v1)

One Google sign-in everywhere. Zer0 is the identity hub: it signs people in with Google, keeps tenants,
members and roles, and issues signed tokens. Every agent (tools0, sales0, cloud0, router0, chatbot0) keeps its
own login page and its own session ("own-seeming login"), but the only way to sign in is "Sign in with Google",
which goes through Zer0. A person signed in to Zer0 once is not asked again (single sign-on).
Agents still make their own access decisions from the verified claims; Zer0 never holds the agents' data.

### Multi-tenant from day one

- **Tenant**: an organisation using Zer0. `smalltech` is the first. Ids are slugs: `[a-z0-9][a-z0-9-]{1,30}`.
- **User**: one Google identity (`sub` from Google, verified email). Any Google account may sign in; it sees
  nothing until it is a member of a tenant.
- **Membership**: (tenant, user, tenant_role) with tenant_role `owner | admin | member`. A user may belong to
  several tenants.
- **Agent role**: (tenant, user, agent, role) with role `viewer | editor | admin`. No row = no access to that
  agent in that tenant. Tenant owners/admins manage memberships and agent roles in Zer0.
- **Domain auto-join** (per tenant, optional): a user whose Google account has hosted domain `hd` = the
  tenant's domain (e.g. `smalltech.in`) joins as `member` on first sign-in and gets the tenant's default agent
  roles (configurable per tenant, e.g. tools0 viewer).
- A Slack workspace (team id) belongs to one tenant. A Slack user maps to a Zer0 user by their Slack profile
  email (needs the Slack scope `users:read.email`).

### Issuer and keys

- Issuer `iss` = Zer0's public base URL (`ZER0_PUBLIC_URL`), e.g. `https://zer0.smalltech.in`.
- Signing: **RS256**, key id `kid`. Public keys at `{iss}/.well-known/jwks.json`. OIDC discovery at
  `{iss}/.well-known/openid-configuration` (gives `authorization_endpoint`, `token_endpoint`, `jwks_uri`).
- Agents fetch JWKS from discovery, cache it (≤ 1 h), and refetch once on an unknown `kid`.
- Allowed clock skew: 60 s.

### Role order

`viewer < editor < admin`. An agent checks "at least viewer" for reads, "at least editor" for changes and for
sensitive extras it chooses (e.g. contact details), "admin" for settings.

### A. Identity on MCP calls (Zer0 → agent)

Zer0 keeps sending the agent's MCP bearer token (service authentication, unchanged) **and** adds:

    X-Zer0-Identity: <JWT>

Claims:

| claim | value |
|---|---|
| `iss` | Zer0 issuer |
| `aud` | the agent's name, e.g. `sales0` (must equal the agent's own name) |
| `sub` | Zer0 user id, stable string, e.g. `u_8f3a…` |
| `email`, `name` | the person's verified Google email and display name |
| `tenant` | tenant slug, e.g. `smalltech` |
| `roles` | this person's roles **for this agent in this tenant**, e.g. `["viewer"]` |
| `slack_user_id` | optional, when the request came from Slack |
| `typ` | `"zer0-identity"` |
| `iat`, `exp`, `jti` | `exp - iat` ≤ 300 s |

Agent rules:
- Verify signature (RS256 from JWKS), `iss`, `aud`, `exp`/`iat`, `typ`.
- `tenant` must be the tenant this deployment serves (`<AGENT>_ZER0_TENANT`, e.g. `smalltech`); otherwise
  refuse. (Later, agents that are multi-tenant map tenant → their own tenant/org.)
- Enforce roles per tool: read tools need `viewer`+. Tools that change something need `editor`+ (none yet).
- A refused call is a tool result with `isError: true` and a plain reason ("You don't have access to sales0.
  Ask a Zer0 admin."), not a JSON-RPC error. `tools/list` may stay unfiltered (Zer0 filters what it offers).
- Rollout switch `<AGENT>_REQUIRE_IDENTITY` (default `false`): when false, a call without the header behaves as
  today (legacy, logged as "no identity"); a call **with** a header is always verified and enforced. When true,
  a missing or invalid header is refused. If the agent has no issuer configured at all, it cannot verify a
  header, so it ignores it and logs that (this lets Zer0 start sending headers before an agent is set up).
- Never log the token. Log `sub`, `tenant`, tool, decision.

### B. Web sign-in for agents (OIDC authorization code + PKCE)

Each agent is a registered OIDC client of Zer0: `client_id` = agent name, a `client_secret`, and exact
redirect URIs (e.g. `https://sales0.smalltech.in/auth/zer0/callback`). Zer0 keeps the client registry
(configured by env/DB; admin page later).

Flow:
1. Agent login page shows "Sign in with Google". It redirects to Zer0's `authorization_endpoint` with
   `response_type=code`, `client_id`, `redirect_uri`, `scope=openid email profile`, `state`, `nonce`,
   PKCE `code_challenge` (S256), and optionally `tenant=<slug>`.
2. Zer0 signs the person in with Google if they have no Zer0 session (one Google login everywhere), then:
   - if `tenant` was given, uses it; else if the person belongs to exactly one tenant, uses it; else shows a
     tenant chooser;
   - if the person has **no role for this client agent** in that tenant, shows "You don't have access to
     <agent> in <tenant>. Ask an admin." and does not redirect with a code.
3. Zer0 redirects to `redirect_uri` with a one-time `code` (valid 60 s) and `state`.
4. Agent POSTs to `token_endpoint` (client_secret_basic, `grant_type=authorization_code`, `code`,
   `redirect_uri`, `code_verifier`) and gets `id_token` (JWT, ≤ 10 min).
5. ID token claims: `iss`, `aud` = client_id, `sub`, `email`, `email_verified`, `name`, `picture`, `nonce`,
   `tenant`, `roles` (for this agent), `iat`, `exp`. Agent verifies them exactly like section A (plus `nonce`),
   then starts its **own** session (its own cookie, its own lifetime, its own logout). It may create/update a
   local user row keyed by (`tenant`, `sub`) and keep its local data (e.g. sales0's per-person Gmail link).
6. Agent logout ends its own session only. "Sign out everywhere" is Zer0's `/logout`.

Rollout switch: `<AGENT>_ZER0_ISSUER` unset → today's login unchanged. Set (with `<AGENT>_ZER0_CLIENT_ID`,
`<AGENT>_ZER0_CLIENT_SECRET`, `<AGENT>_ZER0_TENANT`) → "Sign in with Google" via Zer0 is the login.
`<AGENT>_LEGACY_LOGIN=true` keeps the old login as a break-glass path; default false once Zer0 login is on.

### Testing without Zer0

Each agent tests against a local fake issuer: generate an RSA key in the test, serve JWKS + discovery from a
local HTTP server (or inject the JWKS), mint tokens, and cover: valid token; wrong `aud`; wrong `iss`; expired;
bad signature; unknown `kid` (refetch); wrong `tenant`; missing role; viewer vs editor; header missing with
REQUIRE_IDENTITY false/true; and for web sign-in: state/nonce mismatch, PKCE, code exchange failure.

---

## Zer0's implementation

### Choices within the contract

- **One verifier for both tokens.** The ID token (section B) carries the same claims as the MCP identity token
  plus `email_verified`, `picture` and `nonce`, also has `typ: "zer0-identity"`, and lives **300 s** (the contract
  allows ≤ 10 min). An agent can therefore verify both with the section A rules (plus `nonce`).
- **`roles`** is a one-element list with the role the person has for that agent (`["editor"]`), not expanded to the
  roles below it; agents compare with the order `viewer < editor < admin`.
- **Token response:** `access_token` (opaque, random, accepted nowhere), `token_type: Bearer`, `expires_in: 300`,
  `scope`, `id_token`. There is no userinfo endpoint: everything is in the ID token.
- **Unlinked Slack users.** A Slack email alone never makes anyone a Zer0 user. A Slack user who has not linked their
  account (below) gets the tenant's **default member roles** only when their Slack email is in the tenant's
  auto-join domain, **no Zer0 account has that email** (otherwise that account's membership and roles decide, after
  linking; a removed or downgraded person gets nothing meanwhile), and an admin **never removed that email** from
  the tenant (`tenant_removed_email`). Their MCP identity token has `sub` = `slack:<team id>:<Slack user id>`
  (never a Zer0 user id), `linked: false`, **no `email` claim**, and the unverified Slack profile email in
  `slack_email` (for display only). Every MCP identity token for a linked person has `linked: true` and the verified
  `email`. `linked` and `slack_email` are extra claims; the contract's claims are unchanged.
- **Agents key people on `sub` only.** They must never match or merge people by email when `linked` is false (and
  never by `slack_email`), and should not create durable per-person data for `linked: false` tokens. Email is only
  meaningful for linked people.
- **Signing key:** one active RS256 key (`ZER0_SIGNING_KEY`, `kid` = `ZER0_SIGNING_KEY_ID` or the JWK thumbprint),
  published alone in the JWKS. Rotation: set a new key and kid; agents refetch on the unknown `kid`; tokens signed
  with the old key stop verifying, which is harmless because every token lives ≤ 300 s and is used at once.
  Without the setting Zer0 generates an ephemeral key at start and logs a loud warning, but only when
  `ZER0_PUBLIC_URL` is localhost / 127.0.0.1: anywhere else Zer0 refuses to start, and deploy.sh
  requires the key.

### Endpoints

| Path | What |
|---|---|
| `GET /.well-known/openid-configuration` | discovery: issuer, `authorization_endpoint`, `token_endpoint`, `jwks_uri`, `code` + `S256` + `client_secret_basic` + `RS256` |
| `GET /.well-known/jwks.json` | the public signing key |
| `GET /oauth2/authorize` | authorization endpoint (below) |
| `POST /oauth2/token` | token endpoint (below) |
| `GET /login?return_to=/path` | signs in to Zer0 with Google, then back to `return_to` (a path on Zer0 only, else `/me`) |
| `GET /auth/google/callback` | Google's redirect URI: `<ZER0_PUBLIC_URL>/auth/google/callback` |
| `GET /logout`, `POST /logout` | "sign out everywhere" for Zer0 (a page with a button; the POST needs the CSRF token). Agents' own sessions are theirs |
| `GET /me` | My access: organisations, organisation role, agent roles, linked Slack accounts |
| `GET /admin`, `/admin/t/<tenant>`, `/admin/clients` | admin pages (below) |
| `GET /admin/turns`, `/admin/feedback/summary` | read-only JSON (architecture.md): bearer `ZER0_ADMIN_TOKEN` or a sign-in as owner/admin of the default tenant |
| `POST /api/agents/notify` | an agent tells one person something in Slack (below, "Agent notifications"): the agent's OIDC client credentials |

**Authorize.** An unknown `client_id` or a `redirect_uri` that is not exactly one of the client's registered URIs
is shown as an error page (400) and never redirected. Every other request error is redirected to the redirect URI
with `error`, `error_description` and `state`: repeated parameters, `response_type` other than `code`, `scope`
without `openid`, a missing or malformed `code_challenge`, a method other than `S256`, a malformed `tenant`. Without
a Zer0 session the browser goes to `/login` and comes back. Then the tenant is the `tenant` parameter (the person
must be a member), else their only tenant, else a chooser page listing their tenants (links that add `tenant=`).
Without a role for the client agent in that tenant: "You don't have access to <agent> in <tenant>. Ask an admin."
(403), no code. Otherwise a 302 to `redirect_uri?code=…&state=…`. A code is 32 random bytes, stored as SHA-256,
valid 60 s, bound to client, person, tenant, redirect URI, PKCE challenge and nonce.

**Token.** Only `client_secret_basic` (form-url-encoded id and secret in the Basic header; `client_secret_post` is
refused). Unknown client or wrong secret: 401 `invalid_client` (the comparison takes the same time either way, and
the code is not touched). `grant_type`, `code`, `code_verifier` and `redirect_uri` count only in the POST body; any
of them in the URL query is `invalid_request`. `grant_type` must be `authorization_code`. One SQL statement checks
everything and only then marks the code used: unused, unexpired, issued to this client, for this exact
`redirect_uri`, and `BASE64URL(SHA256(code_verifier))` equal to the challenge. So a code is redeemed once even under
concurrent requests, and a wrong client, redirect URI or verifier cannot burn it. Roles are read again at this
moment: access removed since the code was issued gives `invalid_grant`. HTTPS responses carry
`Strict-Transport-Security`.

### Agent notifications

An agent that is a registered OIDC client (e.g. code0, smallTechOrg/code0 `notify/zer0.py`) asks Zer0 to tell one
person something ("your build needs you", "done", "failed"); Zer0 sends it as a Slack DM from the Zer0 app.

```
POST /api/agents/notify
Authorization: Basic base64(urlenc(client_id) ":" urlenc(client_secret))    # as at the token endpoint
Content-Type: application/json
{ "v": 1, "agent": "code0", "tenant": "smalltech", "recipient_sub": "u_…" | "slack:<team>:<user>",
  "kind": "needs_you" | "succeeded" | "failed", "title": "≤ 150 characters", "text": "≤ 1000 characters",
  "url": "https://…", "demo_url": "https://…" | null, "deadline_at": "2026-12-04T15:10:00Z" | null,
  "dedupe_key": "code0:<build_id>:<event_seq>" }
```

1. **Client.** client_secret_basic exactly as `POST /oauth2/token` (form-url-encoded id and secret, compared in constant
   time whether or not the client exists): otherwise 401 `invalid_client` with `WWW-Authenticate: Basic`, before the
   body is looked at.
2. **Body** (400 `invalid_request` with a plain `error_description`): a JSON object of at most 16 KiB; `v` = 1;
   `agent` and `tenant` strings; `recipient_sub` a Zer0 user id (`u_…`) or `slack:<team id>:<Slack user id>`; `kind`
   one of the three; `title` 1–150 and `text` 1–1000 characters (Unicode code points, not blank); `url` and
   `demo_url` (or null) absolute `https` URLs without user info, at most 2000 characters (`http` only for
   localhost); `deadline_at` null or an ISO-8601 date-time with offset, and only for `needs_you`; `dedupe_key` 1–200
   printable ASCII characters without spaces. Unknown fields are ignored.
3. **Scope** (403 `forbidden`): `agent` must equal the authenticated `client_id`, and `tenant` must be an existing
   tenant within the client's tenant scope (`oidc_client.tenant`; none = any tenant, as for sign-in).
4. **Dedupe.** The pair (agent, `dedupe_key`) is claimed in one statement (`agent_notification`, V7). If the agent sent
   that key in the last 24 hours, nothing is sent and the first answer is repeated (delivered while the first request
   is still sending). Only the key, tenant, sub, kind and outcome are stored, never the title, text or links; rows
   older than two days are deleted.
5. **Recipient.** A `u_` sub must be a member of the tenant (else `unknown_recipient`) with at least `viewer` on the
   agent (else `no_access`); the DM goes to every Slack user linked to them (`slack_user_link`) in a workspace of
   that tenant (none: `no_slack_link`). A `slack:` sub must be in a workspace of the tenant and pass the same checks
   as a question from that Slack user (`AskerAccess`: profile in that workspace, not a guest, Slack Connect user, bot
   or deleted, else `unknown_recipient`; the linked account's roles, or the default roles of an unlinked domain
   member, at least `viewer`, else `no_access`); the DM goes to that Slack user only.
6. **Message** (`conversations.open` + `chat.postMessage`, bot scopes `im:write`, `chat:write`): a header with the
   title and a section with the text, both `plain_text`, which Slack never reads for mentions, links or formatting;
   control characters and bidirectional overrides become spaces, and the title is one line. A context line Zer0 writes
   itself: the kind ("✋ Needs you", "✅ Done", "❌ Failed"), the agent and, for `deadline_at`, Slack's
   `<!date^…^{date_short_pretty} at {time}|… UTC>`, so each reader sees their own local time. Link buttons to `url`
   ("Answer in <agent>" / "Open in <agent>") and `demo_url` ("Open demo"); Slack's click payload for them is ignored.
   The notification text is the kind and the title with `&`, `<`, `>` escaped.
7. **Answer.** `202 {"delivered": true}` when at least one DM was sent, or for a repeat of a delivered key;
   `200 {"delivered": false, "reason": "no_slack_link" | "no_access" | "unknown_recipient"}` (the agent does not retry
   these); `503 {"delivered": false, "reason": "slack_unavailable"}` when every Slack call failed: the key is released,
   so the agent's retry is sent. All answers `Cache-Control: no-store`.

Logs name the agent, tenant, sub, kind and decision only: never the secret, the title, the text or the links. There
is no per-client rate limit (Zer0 has no rate-limit pattern yet); dedupe and the agent's own outbox bound repeats.

**Enabling it for an agent:** register it as an OIDC client (on `/admin/clients`, or `ZER0_OIDC_CLIENTS` +
`ZER0_OIDC_SECRET_<NAME>`), give it the same client id and secret it uses for sign-in, and point it at
`<ZER0_PUBLIC_URL>/api/agents/notify`. Recipients need at least `viewer` on the agent and a linked Slack account.

### Tables (Flyway `V3__identity.sql`)

| Table | Holds |
|---|---|
| `tenant` | `slug`, `name`, `google_domain` (auto-join; null = none; set by operators), `had_owner` (set for good by a trigger). Seed: `smalltech` / smallTech / `smalltech.in` |
| `tenant_default_role` | (tenant, agent, role): roles a new member gets. Seed: smalltech, tools0, viewer |
| `app_user` | `id` (`u_` + 20 random chars), `google_sub` (unique; null until the first Google sign-in), `email` (unique, case-insensitive), `name`, `picture`, `created_at`, `last_login_at` |
| `membership` | (tenant, user, `tenant_role` owner / admin / member) |
| `agent_role` | (tenant, user, agent, role viewer / editor / admin); removed with the membership |
| `invite` | (tenant, lower-case email, tenant role, invited by): accepted or declined by the person on My access |
| `preassigned_role` | (tenant, lower-case email, agent, role, assigned by): agent roles for an email that is not a member yet; applied over the default roles when the person joins (domain auto-join or accepted invite), then deleted. No access by themselves |
| `tenant_removed_email` | (tenant, lower-case email) an admin removed; such an email never gets default roles through Slack (V5) |
| `slack_workspace` | team id → tenant |
| `slack_user_link` | (team id, Slack user id) → user; made by a confirmed one-time link, or by an owner's "Link all Slack workspace members" (V4 removed earlier links) |
| `slack_link_code` | one-time Slack link codes (hash only), team id, Slack user id, Slack email, 60 min, single use |
| `oidc_client` | `client_id` = agent name, SHA-256 of the secret, whether it came from the environment, exact redirect URIs, optional tenant scope, `managed_by` env / admin |
| `oidc_code` | one-time codes (hash only), 60 s |
| `web_session` | Zer0 browser sessions (hash of the cookie value), CSRF token, 7-day expiry |
| `login_state` | a Google sign-in in progress: hashed state, hashed browser binding, nonce, PKCE verifier, return path; 10 min |
| `agent_notification` | (agent, dedupe key) of each agent notification with tenant, sub, kind and outcome, for 24 h dedupe; no message content (V7) |

### Google sign-in (Zer0's own)

Authorization code with PKCE S256, `state` and `nonce`, `prompt=select_account`. The state is bound to the browser
by a second cookie (`__Host-zer0_login`), so a sign-in started in one browser cannot be finished in another (login
CSRF); each state works once. Google's ID token is verified against Google's JWKS (RS256, issuer
`https://accounts.google.com`, audience = `ZER0_GOOGLE_CLIENT_ID`, expiry, nonce), and `email_verified` must be true.
Any Google account may sign in. Then:

1. Find the person by Google `sub`; else by email when that row has no `sub` yet (rows from before this design);
   else create one. An email already tied to another `sub` is refused ("ask a Zer0 admin").
2. Pending invites are **never** applied by signing in, not even the first time: the person accepts (or declines)
   each one on My access, and then gets the invited role with the tenant's default roles.
   Whenever a person joins a tenant (domain auto-join or an accepted invite), agent roles an admin pre-assigned to
   their email replace the defaults for those agents.
3. At the first sign-in only, domain auto-join: when Google's `hd` claim (Workspace accounts only) equals a
   tenant's `google_domain` and the email is in that domain, the person joins as `member` with the default roles.
   Someone an admin removes stays removed.
4. `ZER0_BOOTSTRAP_OWNERS`: such an email becomes owner of `ZER0_DEFAULT_TENANT` only while that tenant has
   **never** had an owner (`tenant.had_owner`, set for good by a trigger the first time anyone is owner). So the
   first listed person to sign in claims it; later owners are made by owners.

The session cookie `__Host-zer0_session` is 32 random bytes (stored as SHA-256), `Secure`, `HttpOnly`,
`SameSite=Lax`, 7 days; a new session replaces the browser's old one. Every form carries the session's CSRF token
(compared in constant time). Pages send `Cache-Control: no-store`, a restrictive CSP with `frame-ancestors 'none'`,
`X-Frame-Options: DENY` and `Referrer-Policy: no-referrer`.

### Slack and MCP calls (section A)

For each Slack question (and each button click) `AskerAccess` works out:

- **Tenant** of the workspace (`team_id`): its `slack_workspace` row; a workspace not seen before is linked to
  `ZER0_DEFAULT_TENANT` only while that tenant has no workspace yet (the first one claims it); any later unknown
  workspace belongs to no tenant and gets no agents. Events without a team id use the default tenant.
- **Slack profile** (`users.info`, every question and click, bot scope `users:read.email`): the user must belong to
  the event's workspace (`team_id`) and must not be a guest (`is_restricted`, `is_ultra_restricted`), a Slack
  Connect user of another organisation (`is_stranger`), a bot or deleted. Otherwise: no agents (legacy mode: the
  legacy lists, but never an identity), no identity, no hint. A profile that cannot be read counts as failing.
- **Person**: only the stored `slack_user_link` (re-checked against the event's team on every use). A link is made
  only through a **one-time link**: Zer0 posts it privately in Slack (`<ZER0_PUBLIC_URL>/link/slack?code=…`, at
  most once an hour per person), the code is 32 random bytes stored as SHA-256 in `slack_link_code`, valid 60
  minutes, single use, bound to team id, Slack user id and the Slack profile email. The person opens it, signs in
  with Google, and confirms (POST with CSRF token); it works only when their Google email equals that Slack email
  (otherwise the code stays unused). The confirmation page shows the Slack display name, avatar and workspace name
  with the warning "Only continue if you just asked Zer0 in Slack and this is your Slack account", and the Slack
  profile is read again on the page and at confirmation: it must still be in the same workspace, have the same email
  and not be a guest or Slack Connect user, or nothing is linked. Matching emails never link anything by themselves,
  except when a tenant **owner** runs **Link all Slack workspace members** (`POST /admin/t/<tenant>/slack/link-members`,
  CSRF, `SlackMembers`): Zer0 reads `users.list` of its own workspace (which must be the tenant's) and links every
  member that passes the profile checks above and whose Slack email is in the tenant's domain and not removed from
  it, to the Zer0 account with that email (a new one, not signed in yet, when there is none). A person who is not a
  member yet joins as `member` with the default roles (and pre-assigned ones); members keep their roles; existing
  links are never changed. Safe to run again when people join.
- **Roles**: a linked person's `agent_role` rows; an unlinked person whose Slack email is in the tenant's domain,
  unknown to Zer0 and never removed from the tenant, gets the tenant's default roles under the pseudo subject
  `slack:<team>:<user>`; anyone else none.

The model is offered an agent's tools only when the person has at least `viewer` on it (and the system prompt
names only those agents). Every `tools/call` to an agent, including confirmed actions, 👍/👎 forwarding and
corrections, carries a freshly minted `X-Zer0-Identity` for that agent (new `jti`, 300 s) next to the agent's bearer
token. Once roles decide (the tenant has had an owner), a call that would go without identity is not made: 👍/👎 is
then not forwarded, a correction is not sent, and a confirmed action is refused. **Confirm re-checks the role**: the
clicker must still have at least `editor` on that agent at the moment of the click. tools0's audience logic is
unchanged.

**Rollout fallback.** Until a tenant has **ever** had an owner, the old per-agent Slack lists
(`ZER0_AGENT_USERS_<NAME>`, unset = everyone) decide which agents are offered for that tenant, no hint is shown,
and the identity header is sent only where the person already has a role (unlinked domain members get the default
roles, so tools0 calls usually carry it). Once an owner exists (the first `ZER0_BOOTSTRAP_OWNERS` sign-in), roles
decide and the lists are ignored for good. A tenant that had owners and has none left gets **no agents at all**
(no fallback). The lists can be removed after the switch.

### Client registry

`ZER0_OIDC_CLIENTS=sales0=https://sales0.smalltech.in/auth/zer0/callback;tools0=https://…` is applied at every
start: redirect URIs come from the setting (each an absolute `https` URL without fragment; `http` only for
localhost). With `ZER0_OIDC_SECRET_<NAME>` set (at least 32 characters; a shorter one is ignored with a warning),
its SHA-256 is the client's secret; without it the secret is
managed on the admin page. Clients can also be added on the admin page. `deploy/deploy.sh` mounts `ZER0_OIDC_SECRET_<NAME>` from Secret Manager
(`zer0-oidc-secret-<name>`) for every MCP agent and for the agents that only sign people in through Zer0
(`OIDC_ONLY_AGENTS`: scraper0, whose one client serves staging and production with two redirect URIs). A client that leaves the setting stays,
managed on the admin page.

### Admin pages

- `/admin/t/<tenant>` for owners and admins: members (organisation role, remove), invite by email (always a
  pending invite the person accepts on My access, and the same answer whether or not the email is known),
  pending invites, the person × agent role grid (none / viewer / editor / admin) and default roles. Only owners
  make or change owners; the last owner cannot be demoted or removed. Membership changes run in one transaction
  with the tenant row locked (`SELECT … FOR UPDATE`), so concurrent changes cannot leave a tenant without owners.
- The **Google domain** (auto-join) can be changed only by **operators**: emails on `ZER0_OPERATORS`, or on
  `ZER0_BOOTSTRAP_OWNERS` while owner of the default tenant. Otherwise a tenant admin could claim another
  organisation's domain.
- `/admin/clients` for operators: clients, redirect URIs, secret status; "Rotate secret" shows the new secret once
  (only its hash is kept); clients whose secret comes from the environment cannot be rotated there.
- `/me`: pending invitations with Accept / Decline (CSRF), organisations, roles, linked Slack accounts.
- `GET/POST /link/slack?code=…`: confirm a Slack link (above).

### Settings

| Setting | Kind | Default |
|---|---|---|
| `ZER0_PUBLIC_URL` | variable | `http://localhost:8090` (deploy: the Cloud Run URL) |
| `ZER0_GOOGLE_CLIENT_ID` | variable | unset: sign-in disabled |
| `ZER0_GOOGLE_CLIENT_SECRET` | secret | |
| `ZER0_SIGNING_KEY` | secret | required unless `ZER0_PUBLIC_URL` is localhost (then an ephemeral key) |
| `ZER0_SIGNING_KEY_ID` | variable | JWK thumbprint of the key |
| `ZER0_DEFAULT_TENANT` | variable | `smalltech` |
| `ZER0_BOOTSTRAP_OWNERS` | variable | none |
| `ZER0_OPERATORS` | variable | none (bootstrap owners who own the default tenant are operators too) |
| `ZER0_OIDC_CLIENTS` | variable | none |
| `ZER0_OIDC_SECRET_<NAME>` | secret | none (admin page) |

### Rollout

1. Google Cloud console → APIs & Services → Credentials → OAuth client ID (Web application); authorized redirect
   URI `<ZER0_PUBLIC_URL>/auth/google/callback`. Consent screen: external (any Google account may sign in).
2. `openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048` → secret `ZER0_SIGNING_KEY`; variable
   `ZER0_SIGNING_KEY_ID` (e.g. `zer0-2026-12`).
3. Variables `ZER0_GOOGLE_CLIENT_ID`, `ZER0_BOOTSTRAP_OWNERS`, `ZER0_OPERATORS`, `ZER0_OIDC_CLIENTS`; secrets
   `ZER0_GOOGLE_CLIENT_SECRET`, `ZER0_OIDC_SECRET_<NAME>` for each agent (`openssl rand -hex 32`, the same value
   as `<AGENT>_ZER0_CLIENT_SECRET` on the agent). Deploy.
4. The bootstrap owner signs in at `/login`; roles now decide in Slack. On `/admin/t/smalltech` give agent roles
   (the people who were on `ZER0_AGENT_USERS_<NAME>` lists first). smallTech people get the default roles on their
   own (domain); to get their own roles in Slack each person follows the one-time link Zer0 sends them once, or an
   owner links everyone at once with "Link all Slack workspace members" on `/admin/t/smalltech`.
5. Agents switch on their side (`<AGENT>_ZER0_ISSUER`, …) and later `<AGENT>_REQUIRE_IDENTITY=true`.
