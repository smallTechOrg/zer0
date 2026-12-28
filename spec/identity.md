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
   PKCE `code_challenge` (S256), and optionally `tenant=<slug>` and `prompt` (below).
2. Zer0 signs the person in with Google if they have no Zer0 session (one Google login everywhere), or always
   when `prompt=select_account` or `prompt=login` asks to choose the Google account again, then:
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

## Zer0 identity contract v1.1 (additive): agent-to-agent calls

v1.1 adds one thing: an agent may call **another agent** on behalf of a person, sanctioned by Zer0. Everything in v1
stays valid and unchanged; an agent that ignores v1.1 keeps working. First use: account0 → inbox0 (GST invoice
pack, account0 `spec/roadmap.md` › P14). Additions to v1 tokens: ID tokens (section B) now also carry `jti`.

### C.1 Token exchange (RFC 8693) at the token endpoint

`POST {token_endpoint}` with `grant_type=urn:ietf:params:oauth:grant-type:token-exchange`, client authentication
`client_secret_basic` as the **calling agent's** OIDC client (same client as its web sign-in), form-encoded body:

| param | value |
|---|---|
| `subject_token` | the person's token the caller holds (below) |
| `subject_token_type` | `urn:ietf:params:oauth:token-type:jwt` (an ID token or an `X-Zer0-Identity`) or `urn:zer0:params:oauth:token-type:delegation` (also `…:mailbox`, E.4, and `…:tenant`, C.6, for background jobs) |
| `requested_token_type` | `urn:zer0:params:oauth:token-type:delegation` or `urn:ietf:params:oauth:token-type:jwt` (default) |
| `audience` | target agent name, e.g. `inbox0` (required for a jwt; not allowed for a delegation) |
| `scope` | space-separated scopes for the target, e.g. `inbox0:invoices.read` (required for a jwt) |

Two exchanges are allowed:

1. **jwt → delegation.** Subject: a Zer0 token with `aud` = the authenticated client, `typ` = `zer0-identity`,
   unexpired, `linked` not false (a pseudo `slack:` subject is refused). An ID token (has `nonce`) gives a
   delegation of **12 hours**; an MCP identity header (no `nonce`) gives **30 minutes**. Each subject `jti` can be
   exchanged once. Response `access_token` = opaque `z0d_…` (32 random bytes, base64url), bound to (client, person,
   tenant). Purpose: the ID token lives 300 s; the agent exchanges it **at sign-in** (or at the start of an MCP call)
   and keeps the delegation server-side, encrypted, for later agent calls.
2. **jwt or delegation → identity for another agent.** Response `access_token` = an `X-Zer0-Identity` JWT for
   `aud` = `audience`, with the v1 section A claims plus:
   | claim | value |
   |---|---|
   | `act` | `{"sub": "<calling agent client_id>"}` (RFC 8693 actor), e.g. `{"sub":"account0"}` |
   | `scope` | the granted scopes, space-separated, e.g. `inbox0:invoices.read` |
   | `roles` | the person's role for the **target** agent in the tenant |
   `exp - iat` ≤ 300 s and never later than the delegation's expiry. `slack_user_id` is copied when the subject had it.

Zer0 issues the identity only if **all** hold at that moment (re-checked on every exchange):
- the client authenticated; the subject verified (and, for a delegation, it exists, is unexpired, unrevoked and
  bound to this client);
- the person (by `sub`) is a member of the tenant and has a role (≥ viewer) on **both** the calling agent and the
  target agent in that tenant;
- a tenant admin has **enabled the agent link** (tenant, source = calling client, target = `audience`), and every
  requested scope is in that link's allowed scopes.

Response (200, RFC 8693): `{"access_token", "issued_token_type", "token_type": "N_A", "expires_in", "scope"?}`.
Errors (400 unless noted, `{"error","error_description"}` with a plain sentence the agent may show):
`invalid_client` (401), `invalid_request` (missing/duplicate/URL-query parameters, wrong type combination),
`invalid_grant` (subject invalid, expired, reused, revoked, unlinked Slack subject, no role on the calling agent),
`invalid_target` ("<person> has no access to inbox0 in <tenant>", "account0 is not allowed to call inbox0 in
<tenant>. Ask a Zer0 admin to enable the agent link."), `invalid_scope` ("Scope inbox0:invoices.read is not
allowed for account0 → inbox0").

### C.2 Revocation

`POST {revocation_endpoint}` (RFC 7009, client_secret_basic, `token=<delegation>`): 200 always; the delegation stops
working at once. Zer0 also revokes a person's delegations on "sign out everywhere" and when their membership is
removed. Discovery adds `revocation_endpoint`, `grant_types_supported` (`authorization_code`,
`urn:ietf:params:oauth:grant-type:token-exchange`) and `token_endpoint_auth_methods_supported`.

### C.3 Agent rules for delegated calls (the receiving agent, e.g. inbox0)

- Verify the header exactly as v1 section A (`aud` = own name, tenant, roles).
- If `act` is present: `act.sub` must equal the caller the agent authenticated by its MCP bearer token (each calling
  agent gets its own bearer token; Zer0's is `zer0`). Each tool that may be called on delegation names the scope it
  needs; a tool whose scope is not in `scope` — or that names no scope — is refused (`isError`, plain reason).
- If `act` is absent, the call is from Zer0 itself and v1 rules apply; a tool may declare itself **delegated-only**
  (refused without `act`).
- Log `sub`, `tenant`, `act.sub`, tool, decision; never the token.

### C.4 Scope names

`<target agent>:<resource>.<action>`, e.g. `inbox0:invoices.read` (inbox0 tools `find_invoices`,
`get_invoice_document`, `list_mailboxes`). The scopes a target offers are configured in Zer0
(`ZER0_AGENT_LINK_SCOPES`) and listed on the agent-links admin page.

### C.5 Borrowed connections: GitHub (SMA-202)

Zer0 holds external connections per tenant and lends them; agents keep no keys of their own. GitHub first: Zer0's
GitHub App, installed on the tenant's organisation by a tenant owner or admin at `/admin/t/<tenant>/connections`.
The app's callback URL is `{issuer}/admin/connections/github/callback` with "request user authorization during
installation" on: Zer0 checks the `state` (bound to the admin's session and tenant, 15 minutes) and, with the OAuth
`code`, that the installer can see the installation (their user token is revoked right after). One installation
belongs to at most one tenant (V13 `tenant_connection`).

To borrow, the agent runs the exchange of C.1 with `requested_token_type` =
`urn:ietf:params:oauth:token-type:access_token`, `audience` = `github` and `scope` = `github:read` and/or
`github:write`, `github:code.write` and/or `github:repo.create`. `audience` `github` gives only an access token, and an access token only for `github`. Zer0 issues it
only if the subject is valid, the person has a role on the calling agent, the tenant admin has enabled the agent link
(caller → `github`) with every requested scope, `github:write`, `github:code.write` and `github:repo.create` come from a
person with the editor role on the caller,
and the tenant has connected GitHub. Response: `{"access_token": "<GitHub installation token>", "issued_token_type",
"token_type": "Bearer", "expires_in" (GitHub's expiry, at most 3600), "scope", "github_account": "<org login>"}`.
The token is narrowed to the scopes: `github:read` = metadata, contents, issues, pull_requests, checks, statuses
(read); `github:write` adds issues and pull_requests write; `github:code.write` adds contents write, pull_requests write
and deployments read (push a branch, open a pull request); `github:repo.create` adds administration write (create
repositories; separate because it can also delete them). The GitHub App must hold these permissions. Errors as in C.1 (`invalid_target` "GitHub is not
connected for <tenant>…", `invalid_scope` "… can only read on GitHub …", `temporarily_unavailable` when GitHub
fails). Zer0 caches installation tokens per permission set until 10 minutes before they expire.

### C.6 Borrowed connections: Trello (SMA-219)

Trello moves from tools0's own key and token into Zer0, like GitHub (C.5) and Google (E): a tenant connection Zer0
holds and lends; agents keep no Trello keys.

- **Connect.** A tenant owner or admin, on `/admin/t/<tenant>/connections`: open https://trello.com/power-ups/admin,
  make or open a Power-Up and copy its API key; paste it, then follow "Get a token that never expires"
  (`https://trello.com/1/authorize?expiration=never&scope=read,write&response_type=token&name=Zer0&key=<key>`, built
  in the browser as the key is typed: a constant inline script the page CSP allows by its SHA-256 hash); paste the
  token; Connect. Zer0 checks the pair with Trello (`GET /1/members/me`, `GET /1/tokens/{token}?fields=dateExpires`;
  key and token only in `Authorization: OAuth oauth_consumer_key="…", oauth_token="…"`) and shows Trello's own
  refusal ("invalid key", "invalid token", "expired token") when it fails. The page never shows the key or token
  again; it shows the account, who connected it and when, the token's expiry ("never expires", or the date with a
  warning within 14 days), the last check, Disconnect, and a red "Trello refused the connection: <reason>. Reconnect."
  with the form when broken.
- **Storage** (V19, columns of `tenant_connection`, provider `trello`): `external_id` = Trello member id,
  `account_login` = username, `secret_enc` = `{"key","token"}` encrypted with AES-256-GCM under
  `ZER0_GOOGLE_CONNECTIONS_KEY` (the same key as E; associated data `tenant_connection:trello:<tenant>`),
  `token_expires_at` (null = never), `verified_at`, `broken_reason`, `broken_at`. Without the key, Trello is not
  offered. A Trello account may serve several tenants (a GitHub installation still belongs to one).
- **Scopes on links** (target `trello`): `trello:read`; `trello:write` needs the editor role on the calling agent.
  **A Trello token cannot be narrowed**: Zer0 lends the same key and token for both scopes, so `trello:read` vs
  `trello:write` is enforced by Zer0's policy (link scopes, roles) and by the agent, not by Trello.
- **Borrow** (person asking): the exchange of C.1 with `subject_token` = the person's token,
  `requested_token_type=urn:ietf:params:oauth:token-type:access_token`, `audience=trello`, `scope=trello:read` and/or
  `trello:write`. Same rules as C.5: the enabled link (caller → `trello`) allows every scope, writes need editor on
  the caller, the tenant has connected Trello and it is not broken. Response:
  `{"access_token": "<Trello token>", "trello_key": "<API key>", "issued_token_type":
  "urn:ietf:params:oauth:token-type:access_token", "token_type": "Bearer", "expires_in": 300, "scope",
  "trello_account": "<username>"}`. The Trello token itself never expires; `expires_in` is Zer0's lease: the agent
  borrows again after 5 minutes and never stores it. Log reason `trello_token`.
- **Background jobs** (nobody asking): `subject_token=<tenant slug>`,
  `subject_token_type=urn:zer0:params:oauth:token-type:tenant`, only with `requested_token_type=…:access_token`,
  `audience=trello` and `scope` exactly `trello:read`. The caller must be an authenticated agent (client_secret_basic)
  with an enabled link `<agent> → trello` in that tenant allowing `trello:read`. No person is involved, so no person or
  role is checked; everything else as above. Another audience or token type with this subject is `invalid_request`,
  another scope `invalid_scope`; an unknown tenant is refused like a missing link (`invalid_target`). Log reason
  `trello_token_background`.
- **Re-check.** Before lending, when Zer0 last checked the pair more than 10 minutes ago it calls
  `GET /1/members/me` again. A 401 marks the connection broken (`broken_reason` = Trello's text) and refuses
  `invalid_target` "Trello no longer accepts Zer0's connection (<reason>). Ask a Zer0 admin to reconnect it at
  <issuer>/admin/t/<tenant>/connections."; so does every borrow until an admin reconnects (which clears it). A token
  past its expiry is broken ("expired token") without asking Trello. Any other Trello failure (5xx, timeout, 429,
  other 4xx) refuses `temporarily_unavailable` and changes nothing.
- **Errors** as in C.1: `invalid_target` "Trello is not connected for <tenant>. Ask a Zer0 admin to connect it at
  <issuer>/admin/t/<tenant>/connections." / "<agent> is not allowed to use Trello in <tenant>. Ask a Zer0 admin to
  enable the agent link <agent> → trello."; `invalid_scope` "Scope trello:write is not allowed for <agent> → trello."
  / "<person> can only read on Trello: changes need the editor role on <agent>."

### C.7 Borrowed connections: Figma (content0)

Same shape as C.5: Zer0 holds one Figma connection per tenant and lends it; agents keep no Figma keys. First user:
content0 (brand setup reads a design file's styles and frames' text).

> **Assumed (owner decision, 2026-12-22):** the connection is a Figma **personal access token** that a tenant owner
> or admin pastes on `/admin/t/<tenant>/connections`; there is no Figma OAuth app for now. OAuth can come later
> behind the same contract (same audience, scope and answer; only `figma_header` changes to `Authorization`).

- **Connect.** The admin pastes the token in the Figma section of the connections page ("Save" stores or replaces
  it, "Remove" deletes it). Zer0 checks it once with Figma (`GET https://api.figma.com/v1/me`, header
  `X-Figma-Token`); a token Figma refuses is not stored. The Figma account (the token owner's email, else handle) is
  shown on the page and returned to agents.
- **Storage.** V20 `figma_connection(tenant)`: the token encrypted with AES-256-GCM, associated data
  `figma_connection:<tenant>`, under `ZER0_FIGMA_CONNECTIONS_KEY`, which falls back to `ZER0_GOOGLE_CONNECTIONS_KEY`
  (one connections key in production; the associated data keeps the two kinds apart). Without a key, Figma is not
  offered. Every change writes `connection_change tenant provider=figma before after by`; never the token.
- **Scope on links** (target `figma`): `figma:read` only, which needs the viewer role on the calling agent. A
  personal access token reaches what its owner can see in Figma; Zer0 cannot narrow it, so `figma:read` is enforced
  by the agent link and by the token the admin stores (Figma lets a token be created with read scopes only; the
  page asks for one).
- **Lending.** The exchange of C.1 with `requested_token_type` = `urn:ietf:params:oauth:token-type:access_token`,
  `audience` = `figma`, `scope` = `figma:read`. `audience` `figma` gives only an access token. Zer0 issues it only if
  the subject is valid, the person has a role (≥ viewer) on the calling agent, the tenant admin has enabled the agent
  link (caller → `figma`) with `figma:read`, and the tenant has connected Figma. Response (200):

  | field | value |
  |---|---|
  | `access_token` | the stored Figma token |
  | `issued_token_type` | `urn:ietf:params:oauth:token-type:access_token` |
  | `token_type` | `Bearer` |
  | `expires_in` | `3600`: a lease, not Figma's expiry. The agent asks again after it instead of keeping the token, so removing the connection or the link takes effect within the hour |
  | `scope` | `figma:read` |
  | `figma_account` | the Figma account's email, else its handle, else `null` |
  | `figma_header` | the HTTP header to send the token in: `X-Figma-Token` for a personal access token |

  Errors as in C.1: `invalid_target` ("Figma is not connected for <tenant>. Ask a Zer0 admin to connect it at
  …/connections."; also a missing or disabled link, and a stored token Figma no longer accepts), `invalid_scope` (a
  scope other than `figma:read`, or one the link does not allow), `temporarily_unavailable` (Figma could not be
  reached while re-checking the token). Zer0 re-checks the stored token with Figma at most every 10 minutes per
  tenant. Each exchange logs `reason=figma_token` (or `figma_token_background`).
- **Background jobs.** As E.4: `subject_token=<email>`, `subject_token_type=urn:zer0:params:oauth:token-type:mailbox`,
  `requested_token_type=…:access_token`, `audience=figma`, `scope=figma:read`. The email names a person in exactly one
  tenant whose verified Google domain is the email's domain, who is a member there and holds a role on the calling
  agent; the link and connection rules are the same. The person selects the tenant and whose role allows the call; the
  token lent is the tenant's.

### Testing without Zer0 (v1.1)

The fake issuer also serves the token-exchange grant and revocation, and covers: delegation from ID token (12 h) and
from identity (30 min); jti reuse refused; identity with `act` + `scope`; link disabled / scope not allowed / no role
on target → the matching error; revoked delegation; on the receiving side: `act.sub` ≠ bearer caller, missing scope,
delegated-only tool without `act`.

---

### D. Claude as an MCP client (SMA-225)

People use Zer0 from Claude (claude.ai, Desktop, Claude Code) by adding the connector `<ZER0_PUBLIC_URL>/mcp`.
`/mcp` is an MCP server (Streamable HTTP, plain JSON answers, no sessions) and a gateway to the agents.

- **Discovery.** Without a token `/mcp` answers 401 with `WWW-Authenticate: Bearer resource_metadata=…`.
  `/.well-known/oauth-protected-resource[/mcp]` (RFC 9728) names Zer0 as the authorization server.
  `/.well-known/oauth-authorization-server` (RFC 8414) adds `registration_endpoint`.
- **Registration** (`POST /oauth2/register`, RFC 7591): only public clients (`none`). The redirect URIs must be
  Claude's (`ZER0_CLAUDE_REDIRECT_URIS`) or loopback `http`. At most 300 registrations an hour; unused ones are
  dropped after a day. Client ids start with `mcp_`.
- **Authorize:**
  - PKCE S256 and an exact redirect URI are required; `resource` must be `<issuer>/mcp` when given; no `openid`
    scope is needed.
  - The tenant is chosen as for agents. The tenant must have Claude turned on (tenant admin page; off by default).
  - The person approves on a consent page. "Allow" is a link carrying an HMAC of the request keyed by the session's
    CSRF secret: a plain link, because the pages' CSP has `form-action 'self'`.
- **Token** (no client authentication, `client_id` in the body):
  - `authorization_code` makes a grant (person, tenant, client) and returns a 1-hour access token plus a 30-day
    refresh token.
  - `refresh_token` rotates the refresh token, and the old one stops working.
  - Membership and the tenant switch are checked again on both grants.
  - The access token is a JWT with `typ: zer0-mcp`, `aud: <issuer>/mcp` and `gid` (the grant). Every `/mcp`
    request checks the grant is live, the person is still a member, and Claude is still on.
- **Revoke:** the person disconnects on `/me`. A client may revoke a refresh or access token at `/oauth2/revoke`.
  Turning Claude off for a tenant stops all its connections at once.
- **Tools:**
  - `tools/list` shows the tools of the agents the person has at least viewer on in the grant's tenant, named
    `<agent>__<tool>`. Injected and code-only arguments and tools are left out, as for the model in Slack.
    `readOnlyHint` comes from the agent; any other tool is also marked `destructiveHint`, so Claude asks first.
  - `tools/call` sends the call with the person's X-Zer0-Identity for that agent. The audience is the person alone
    (their linked Slack id in the tenant, else `zer0:<id>`, plus their email). Each call is logged as `mcp_call`.

### E. Google connections held by Zer0 (SMA-190)

**Main path: Google Workspace, one admin approval.** Zer0 has its own keyless delegation identity, `zer0-workspace`
(client ID `118295084311257856308`); zer0-run signs JWTs for it with IAM signJwt.
- On `/admin/t/<tenant>/connections` the tenant admin sees the client ID and the scope list to paste into the Google
  Admin console › Security › API controls › Domain-wide delegation.
- "Check and turn on" asks Google for a token for each scope, acting as the admin, whose email must be in the
  tenant's `google_domain`. The scopes that work are stored in `tenant.google_workspace_scopes` (V16). Empty means off.
- From then on, a token exchange with `audience=google` for a person whose email is in that domain returns a token
  acting as them (`google_access: workspace`), cached until 5 minutes before it expires. A scope the admin did not
  approve is refused with a plain reason.
- No employee does anything, and `/me` shows nothing to connect for people the Workspace access covers.

**Fallback: each person connects** (people outside the domain, or tenants without Workspace access):


- **Connect.** `GET /me/google/connect?tenant=` (a link, since the page CSP allows forms only to this site). It asks
  Google for every Google scope that the organisation's enabled links `<agent> → google` use, with `access_type=offline`,
  `prompt=consent`, `include_granted_scopes=true` and PKCE. It returns through `/auth/google/callback`, where
  `login_state.purpose = google_connect:<tenant>` marks it as a connect rather than a sign-in. The Google account must
  be the one the person signs in to Zer0 with; any other account is refused and revoked at Google.
- **Storage.** `google_connection(tenant, user_id)` holds the Google sub and email, the granted scopes, and the
  refresh token encrypted with AES-256-GCM under `ZER0_GOOGLE_CONNECTIONS_KEY` (secret
  `zer0-google-connections-key`). The associated data is the tenant and person. Without the key, Google is not
  offered.
- **Scopes on links** (target `google`): `google:gmail.read`, `google:gmail.modify`, `google:gmail.compose`,
  `google:gmail.settings`, `google:drive.read`, `google:drive`, `google:sheets`, `google:calendar.read`. The read
  scopes need viewer; every other scope needs editor on the calling agent.
- **Lending.** A token exchange with `requested_token_type=…:access_token` and `audience=google`. Every time, Zer0
  checks that the link is enabled with the scopes, the person's role, and the connection with those Google scopes. It
  then refreshes at Google, narrowed to exactly those Google scopes, and answers `{access_token, token_type: Bearer,
  expires_in, scope, google_email}`.
- **When the grant is gone.** If Google answers `invalid_grant` (revoked, expired, or the person removed Zer0), the
  connection is removed and the agent is told to have the person connect again on `/me`.
- **More scopes later.** If links now use scopes the connection lacks, `/me` shows "Allow more". Disconnecting there
  deletes the row and revokes the token at Google.
- **Google's checks.** Gmail modify and compose are restricted scopes. Until Zer0's Google app is verified, Google
  shows an "unverified app" screen and limits it to 100 users. That's fine for smallTech; customers need verification
  first (SMA-126).

## Zer0's implementation

#### E.4 Background jobs (SMA-235)

An agent's scheduled job (no person asking, e.g. sales0's Gmail sync) asks Zer0 for a mailbox by email. It is the same
token exchange, authenticated with the agent's client secret, with `subject_token=<email>`,
`subject_token_type=urn:zer0:params:oauth:token-type:mailbox`, `requested_token_type=...:access_token`,
`audience=google` and the `google:*` scopes it needs. Zer0 lends access as that person only when:

- the email is a known Zer0 person in exactly one tenant whose verified Google domain is the email's domain;
- they are a member there and hold a role on the calling agent (editor for scopes that change something);
- the link `<agent> → google` is enabled and allows every requested scope;
- Workspace access covers them (else their own `/me` connection, as for a person asking).

**Decided (Sai, 2026-12-17):** background jobs ask Zer0, and Zer0 decides. Who an agent may act as is who has a role
on it in Zer0: removing someone's role stops it at once. A mailbox subject gives nothing but a Google access token
or (C.7) the tenant's Figma token. Each exchange logs `reason=google_token_background` (`figma_token_background`).

**content0 → google.** content0 (brand sources from Google Docs and Drive files) borrows Google like sales0: a tenant
admin adds the link `content0 → google` on the agent-links page with `google:drive.read` (a viewer scope; Google Docs
are read through Drive's export, so no separate Docs scope is needed). Person and background subjects both work.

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
| `GET /.well-known/openid-configuration` | discovery: issuer, `authorization_endpoint`, `token_endpoint`, `jwks_uri`, `code` + `S256` + `client_secret_basic` + `RS256`, `prompt_values_supported` (`none`, `login`, `select_account`) |
| `GET /.well-known/jwks.json` | the public signing key |
| `GET /oauth2/authorize` | authorization endpoint (below) |
| `POST /oauth2/token` | token endpoint (below) |
| `GET /login?return_to=/path` | signs in to Zer0 with Google, then back to `return_to` (a path on Zer0 only, else `/me`). With a Zer0 session it goes straight to `return_to`; with `prompt=select_account` (or `login`) it always asks Google |
| `GET /auth/google/callback` | Google's redirect URI: `<ZER0_PUBLIC_URL>/auth/google/callback` |
| `GET /logout`, `POST /logout` | "sign out everywhere" for Zer0 (a page with a button; the POST needs the CSRF token). Agents' own sessions are theirs |
| `GET /me` | My access: organisations, organisation role, agent roles, linked Slack accounts |
| `GET /admin`, `/admin/t/<tenant>`, `/admin/clients` | admin pages (below) |
| `GET /admin/turns`, `/admin/feedback/summary` | read-only JSON (architecture.md): bearer `ZER0_ADMIN_TOKEN` or a sign-in as owner/admin of the default tenant |
| `POST /api/agents/notify` | an agent tells one person something in Slack (below, "Agent notifications"): the agent's OIDC client credentials |
| `POST /oauth2/token` (v1.1) | also the token-exchange grant (contract C.1) |
| `POST /oauth2/revoke` (v1.1) | delegation revocation (contract C.2) |
| `GET /admin/t/<tenant>/agent-links`, `POST …/agent-links` (v1.1) | agent links page (below) |

**Authorize.** An unknown `client_id` or a `redirect_uri` that is not exactly one of the client's registered URIs
is shown as an error page (400) and never redirected. Every other request error is redirected to the redirect URI
with `error`, `error_description` and `state`: repeated parameters, `response_type` other than `code`, `scope`
without `openid`, a missing or malformed `code_challenge`, a method other than `S256`, a malformed `tenant`. Without
a Zer0 session the browser goes to `/login` and comes back. Then the tenant is the `tenant` parameter (the person
must be a member), else their only tenant, else a chooser page listing their tenants (links that add `tenant=`).
Without a role for the client agent in that tenant: "You don't have access to <agent> in <tenant>. Ask an admin."
(403), no code. Otherwise a 302 to `redirect_uri?code=…&state=…`. A code is 32 random bytes, stored as SHA-256,
valid 60 s, bound to client, person, tenant, redirect URI, PKCE challenge and nonce.

**Prompt.** `prompt` is a space-separated list. Unknown values (e.g. `consent`) are ignored. A repeated `prompt`
parameter is `invalid_request`.

| `prompt` | What Zer0 does |
|---|---|
| absent | as above: an existing Zer0 session is used silently, else `/login` and back |
| `none` | never shows a page. With a session, as above. Without one: `error=login_required`. When the tenant chooser would be needed: `error=interaction_required`. When the person has no access (the named `tenant` is not one of theirs, no membership for this client, or no role for this agent): `error=access_denied` instead of the 403 page. All go to the redirect URI with `state`. `none` with any other value: `invalid_request` |
| `login`, `select_account` | asks Google which account, even with a Zer0 session: 302 to `/login?prompt=select_account&return_to=<this request without prompt>` |

The return path is the same authorize request with `prompt` removed. So after Google it uses the new session and
issues the code; it never goes to Google again (no loop). It is a path on Zer0, checked like any `return_to`.
If the person picks another Google account, Zer0's session becomes that person: the browser's old session row is
deleted and a new one is created (as at every sign-in). If the Google sign-in is cancelled or refused, or the state
is not valid, the callback shows the failure page, no code is issued, and the old Zer0 session stays as it was.
The MCP (Claude) authorize path ignores `prompt`.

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
  "dedupe_key": "code0:<build_id>:<event_seq>", "ref": "<build or change id>" | null,
  "action": { "tool": "approve_repo_change", "label": "Approve plan", "args": { "change_id": "b_…", "plan_version": 2 } } | null }
```

1. **Client.** client_secret_basic exactly as `POST /oauth2/token` (form-url-encoded id and secret, compared in constant
   time whether or not the client exists): otherwise 401 `invalid_client` with `WWW-Authenticate: Basic`, before the
   body is looked at.
2. **Body** (400 `invalid_request` with a plain `error_description`): a JSON object of at most 16 KiB; `v` = 1;
   `agent` and `tenant` strings; `recipient_sub` a Zer0 user id (`u_…`) or `slack:<team id>:<Slack user id>`; `kind`
   one of the three; `title` 1–150 and `text` 1–1000 characters (Unicode code points, not blank); `url` and
   `demo_url` (or null) absolute `https` URLs without user info, at most 2000 characters (`http` only for
   localhost); `deadline_at` null or an ISO-8601 date-time with offset, and only for `needs_you`; `dedupe_key` 1–200
   printable ASCII characters without spaces; `ref` (optional, null = absent) 1–100 printable ASCII characters without
   spaces. Unknown fields are ignored.
3. **Scope** (403 `forbidden`): `agent` must equal the authenticated `client_id`, and `tenant` must be an existing
   tenant within the client's tenant scope (`oidc_client.tenant`; none = any tenant, as for sign-in).
4. **Dedupe.** The pair (agent, `dedupe_key`) is claimed in one statement (`agent_notification`, V17). If the agent sent
   that key in the last 24 hours, nothing is sent and the first answer is repeated (delivered while the first request
   is still sending). Only the key, tenant, sub, kind and outcome are stored, never the title, text or links; rows
   older than two days are deleted. A delivered notification is also kept as a turn (cost 0, no asker) in the person's DM conversation with Zer0, so a reply there ("approve it") reaches the agent with the notification as what Zer0 said last; a failure to keep it never undoes the delivery, and a dedupe repeat is not kept twice.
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
   **In the thread where it was asked.** When Zer0's agent calls an agent's start tool in a Slack conversation and the
   result names the work it began (code0: `change_id` of `start_repo_change`, `build_id` of `start_build`), Zer0 records
   (agent, ref, tenant, Slack team, channel, thread key, asker) in `agent_origin` (V18; no text; rows older than 30
   days are deleted). A notification with a `ref` for which such a row exists in the same tenant, whose asker is the
   recipient (a `slack:` sub compared directly; a `u_` sub through its Slack links in that workspace), is posted in that
   channel and thread instead of by DM (a top-level DM: top level of that DM), with a `<@asker>` line Zer0 builds
   itself so the asker is pinged, and is kept as a turn of that thread's conversation, so "approve it" there reaches
   the agent. Never at the agent's request: an agent only gives the `ref`; the channel is only ever one Zer0 recorded
   from its own conversation. No `ref`, no origin, another recipient, or a failed post (`not_in_channel`,
   `channel_not_found`, archived): the DM above. Dedupe is unchanged.
   **Action button.** `action` (only for `needs_you`; unknown keys refused) adds a primary button. `tool` must be on a
   Zer0-side allowlist of notification-actionable tools (today `code0:approve_repo_change`) and be a tool the
   authenticated agent itself exposes in Zer0's registry (never another agent's); `label` 1–30 plain characters;
   `args` at most 5 entries, keys `[a-z][a-z0-9_]*`, values strings (≤200) or integers; else 400. Zer0 stores it
   (`agent_notify_action`, V18); the button carries only that row's id. Only the notification's recipient (a `slack:`
   sub, or the Slack account linked to the `u_` sub) may press it, anyone else is told so ephemerally; the tool runs
   once (claimed in one statement) through Zer0's confirm-path pieces, as the person who pressed, with their own
   identity and roles (the agent checks them again; Zer0 requires editor). On success the button is replaced by
   "Approved by <@U> — code0 is making the change"; on a refusal the agent's reason is shown to that person only and
   the button stays. The remembered turn names the tool and its args, so "approve it" typed in the thread also works
   (Zer0's agent proposes `approve_repo_change`, the person confirms as usual).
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
| `agent_link` (V7, v1.1) | (tenant, `source_agent`, `target_agent`) primary key, `scopes` (space-separated), `enabled`, `created_by`, `created_at`, `updated_by`, `updated_at`. No row = not allowed |
| `delegation_grant` (V7, v1.1) | `id`, SHA-256 of the `z0d_` token, `client_id`, `user_id` (Zer0 user id = `sub`), `tenant`, `subject_jti` (unique: one delegation per subject token), `source` (`id_token` / `identity`), `created_at`, `expires_at`, `revoked_at`, `slack_user_id` (copied from the subject) |
| `agent_notify_action` | the action of a notification button (tool, small args, recipient); 30 days (V18) |
| `agent_origin` | (agent, ref, tenant) → Slack team, channel, thread key and asker of work Zer0 started for a person, so notifications about it reply in that thread; no message content; 30 days (V18) |
| `agent_notification` | (agent, dedupe key) of each agent notification with tenant, sub, kind and outcome, for 24 h dedupe; no message content (V17) |

**Token exchange (v1.1) implementation.** `TokenExchange` in `identity/` (called by `OidcProviderController` for the
grant type): client auth as for codes (constant time, `client_secret_basic` only, parameters only in the body);
subject JWTs verified with Zer0's own key (`IdentityTokens`); the person, memberships and `agent_role` rows read in
one transaction with the `agent_link` row; then `IdentityTokens.mintDelegated(person, tenant, target, roles, act,
scope, maxExp)`. Delegations are stored hashed; expired rows are deleted daily. Each exchange writes one log line
(`token_exchange client sub tenant audience scope decision reason`). The access rule runs on every exchange, so a
role removed or a link disabled takes effect on the next call (≤ 300 s for identities already issued).

**Agent links page** (`/admin/t/<tenant>/agent-links`, owners and admins, CSRF on every POST): a table of links
(source → target, scopes as checkboxes from `ZER0_AGENT_LINK_SCOPES`, enabled, last changed by/when), **Add link**
(source and target chosen from the registered OIDC clients that are also MCP agents; source ≠ target; when the target
is a connection (`github`, `google`, `trello`) the source may be any registered OIDC client, since the exchange authenticates
the OIDC client, not an MCP server), **Enable /
Disable**, **Save scopes**. Text under the table: "A link lets <source> act for a person who has access to both agents,
with only the scopes ticked. Zer0 checks the person's roles on every call." Changes are audit-logged
(`agent_link_change tenant source target before after by`).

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
managed on the admin page. Clients can also be added on the admin page. The agent registry (`src/main/resources/agents.json`, spec/agent-standard.md) lists every agent's redirect URIs and
is applied first; `ZER0_OIDC_CLIENTS` adds or overrides. `deploy/deploy.sh` mounts `ZER0_OIDC_SECRET_<NAME>` from
Secret Manager (`zer0-oidc-secret-<name>`) for every registry agent. A client that leaves the setting stays,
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
| `ZER0_AGENT_LINK_SCOPES` (v1.1) | variable | `inbox0=inbox0:invoices.read` (format `agent=scope scope;agent2=…`): the scopes each target agent offers on the agent-links page |
| `ZER0_DELEGATION_TTL_SIGNIN` / `ZER0_DELEGATION_TTL_IDENTITY` (v1.1) | variable | `PT12H` / `PT30M` |
| `ZER0_GOOGLE_CONNECTIONS_KEY` | secret `zer0-google-connections-key` | none: Google connections (E) and Trello (C.6) are off. Base64 of 32 random bytes; encrypts both |
| `ZER0_TRELLO_API_URL` (SMA-219) | variable | `https://api.trello.com/1` (tests point it at a fake) |
| `ZER0_FIGMA_CONNECTIONS_KEY` (C.7) | secret | `ZER0_GOOGLE_CONNECTIONS_KEY`; neither set: Figma is not offered |
| `ZER0_FIGMA_API_URL` (C.7) | variable | `https://api.figma.com` |

Assumed (v1.1): a 12-hour delegation from sign-in matches the longest agent session in use (tools0: 12 h absolute);
a person who signs out of Zer0 everywhere or loses a role stops agent-to-agent calls at once (revocation / per-call
check), so the longer lifetime does not widen access.
Assumed (v1.1): unlinked Slack subjects (`linked: false`) cannot get delegations, because agents must not create
durable per-person state for them and the person has no Zer0 account to hold agent roles.
Assumed (v1.1): ID tokens carry no `typ` (an ID token must not pass as an identity token), so the exchange tells the two
subject kinds apart as: `typ: "zer0-identity"` without `nonce` = identity token (30 min); no `typ` with `nonce` = ID token
(12 h); anything else (e.g. an ID token from a sign-in without `nonce`) is `invalid_grant`. Agents always send a nonce.
Assumed (v1.1): `delegation_grant` also keeps the subject's `slack_user_id` (nullable), so identities minted from a
delegation carry it as C.1 asks; a jwt → identity exchange does not use up the subject's `jti` (only delegations do).
Assumed (v1.1): `act` names only the direct caller; chained delegation (an agent passing an `act` token on to a third
agent) is refused — a subject token that already has `act` is `invalid_grant`.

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
