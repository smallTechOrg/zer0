#!/usr/bin/env bash
# Zer0 hosted deploy: Cloud Run service `zer0` (one instance always on: every agent sign-in goes through it; Slack events over HTTP) and a database role on the
# EXISTING Cloud SQL instance (the app creates its database `zer0` at first boot).
#
#   deploy/deploy.sh                 DRY RUN (default): prints every command, executes nothing
#   deploy/deploy.sh --apply         runs them
#   deploy/deploy.sh --step deploy   only one step (repeatable): wif | db-user | deploy | verify | domain
#
# Default steps: db-user deploy verify. `wif` (one-time GitHub Actions trust) and `domain` only run when asked.
# Secrets live in Secret Manager (SECRET_ENV below: env name ZER0_FOO_BAR <- secret zer0-foo-bar, mounted with
# --set-secrets) and the service runs as zer0-run, which can read only those (infra repo, SMA-118). Rotate a value by
# adding a secret version and redeploying. Other settings are plain env vars from THIS process's environment (GitHub
# Actions fills them from the `production` environment), written to a private temporary file and never printed.
# Required secrets: zer0-slack-bot-token zer0-slack-signing-secret zer0-database-password zer0-mcp-token-tools0
#   zer0-signing-key (Zer0 refuses to start on a non-localhost ZER0_PUBLIC_URL without it), and zer0-router0-api-key
#   (Zer0's router0 token, mounted as ZER0_LLM_API_KEY; the model is called only through router0). Identity hub:
#   zer0-google-client-secret once
#   ZER0_GOOGLE_CLIENT_ID is set.
# Optional per agent (deploys without them; the agent is simply not added / its secret is managed on the admin page):
#   zer0-mcp-token-<agent> (sales0 cloud0 router0 chatbot0 account0 inbox0) and zer0-oidc-secret-<agent>.
set -euo pipefail

PROJECT="${PROJECT:-ai-agent-boilerplate0}"
PROJECT_NUMBER="${PROJECT_NUMBER:-870371939888}"
REGION="${REGION:-us-central1}"
INSTANCE="${INSTANCE:-ai-agent-db}"
DB_HOST="${DB_HOST:-10.110.112.7}"
SA="${SA:-zer0-run@ai-agent-boilerplate0.iam.gserviceaccount.com}"   # reads only its own secrets
DEPLOYER_SA="${DEPLOYER_SA:-zer0-deployer@ai-agent-boilerplate0.iam.gserviceaccount.com}"
GITHUB_REPO="${GITHUB_REPO:-smallTechOrg/zer0}"
WIF_BRANCHES="${WIF_BRANCHES:-'refs/heads/main','refs/heads/feature/zer0-slack-front-door-20261201-0031-v0.1'}"
SERVICE="${SERVICE:-zer0}"
DB_NAME="${DB_NAME:-zer0}"
DB_USER="${DB_USER:-zer0_app}"
DOMAIN="${DOMAIN:-}"   # e.g. zer0.smalltech.in (the website is served by this service; see the domain step)
SERVICE_URL="${SERVICE_URL:-https://zer0.smalltech.in}"   # the public domain; never the Cloud Run run.app URL
# The agents' MCP servers, always on their own domains. tools0 is always listed; the others only when their token is
# set: each agent's MCP endpoint is disabled without its own token, so listing one without a token would only show it
# as down. "name|url".
MCP_AGENTS=("sales0|https://sales0.smalltech.in/mcp" "cloud0|https://cloud0.smalltech.in/mcp" "router0|https://api.router0.smalltech.in/mcp" "chatbot0|https://chatbot0.smalltech.in/mcp"
  "account0|https://account0.smalltech.in/mcp" "inbox0|https://inbox0.smalltech.in/mcp")
MCP_TOKEN_ENV=()
# ZER0_AGENT_USERS_<NAME>: bootstrap fallback, used only while the tenant has no owner (unset = everyone).
MCP_USERS_ENV=(ZER0_AGENT_USERS_TOOLS0)
# ZER0_OIDC_SECRET_<NAME>: each agent's OIDC client secret (optional; else managed on Zer0's admin page).
OIDC_SECRET_ENV=(ZER0_OIDC_SECRET_TOOLS0)
# Agents that sign people in through Zer0 but have no MCP server for Zer0 (yet): only their OIDC client secret.
OIDC_ONLY_AGENTS=(scraper0)
for a in "${OIDC_ONLY_AGENTS[@]}"; do OIDC_SECRET_ENV+=("ZER0_OIDC_SECRET_$(echo "$a" | tr '[:lower:]' '[:upper:]')"); done
for a in "${MCP_AGENTS[@]}"; do
  up="$(echo "${a%%|*}" | tr '[:lower:]' '[:upper:]')"
  MCP_TOKEN_ENV+=("ZER0_MCP_TOKEN_$up"); MCP_USERS_ENV+=("ZER0_AGENT_USERS_$up"); OIDC_SECRET_ENV+=("ZER0_OIDC_SECRET_$up")
done
# A secret is usable when it has an enabled version (metadata only; values are never read). Terraform creates empty
# containers, and --set-secrets NAME:latest on a container without a version would fail the deploy.
# If the caller may not list versions, fall back to "the secret exists" (the previous rule).
secret_ready() {
  local out
  if out="$(gcloud secrets versions list "$1" --project "$PROJECT" --filter='state=ENABLED' --limit 1 --format='value(name)' 2>/dev/null)"; then
    [ -n "$out" ]
  else
    gcloud secrets describe "$1" --project "$PROJECT" >/dev/null 2>&1
  fi
}
default_mcp_servers() {
  local list="tools0=https://tools0.smalltech.in/mcp" a tok
  for a in "${MCP_AGENTS[@]}"; do
    # An agent is listed when its token exists: in Secret Manager (zer0-mcp-token-<name>), or in this environment.
    tok="ZER0_MCP_TOKEN_$(echo "${a%%|*}" | tr '[:lower:]' '[:upper:]')"
    if [ -n "${!tok:-}" ] || secret_ready "zer0-mcp-token-${a%%|*}"; then
      list="$list,${a%%|*}=${a#*|}"
    fi
  done
  echo "$list"
}
MCP_SERVERS="${ZER0_MCP_SERVERS:-$(default_mcp_servers)}"
# OIDC clients whose production redirect URIs are fixed here (P15): added to ZER0_OIDC_CLIENTS (the GitHub variable)
# unless that already names them. Clients not listed in ZER0_OIDC_CLIENTS stay, managed on Zer0's admin page.
# "name=redirect_uri"; each one's secret is ZER0_OIDC_SECRET_<NAME> (secret zer0-oidc-secret-<name>, optional).
PROD_OIDC_CLIENTS=("account0=https://account0.smalltech.in/auth/zer0/callback" "inbox0=https://inbox0.smalltech.in/auth/zer0/callback")
with_prod_oidc_clients() {
  local list="${ZER0_OIDC_CLIENTS:-}" c names
  names=";$(echo "$list" | tr -d ' ' | sed 's/=[^;]*//g');"   # ";sales0;tools0;" (names only)
  for c in "${PROD_OIDC_CLIENTS[@]}"; do
    [[ "$names" == *";${c%%=*};"* ]] && continue
    if [ -n "$list" ]; then list="$list;$c"; else list="$c"; fi
  done
  echo "$list"
}
ZER0_OIDC_CLIENTS="$(with_prod_oidc_clients)"; export ZER0_OIDC_CLIENTS

cd "$(dirname "$0")/.."

APPLY=0
STEPS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --apply) APPLY=1 ;;
    --step) shift; STEPS+=("${1:?--step needs a name}") ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done
[ ${#STEPS[@]} -eq 0 ] && STEPS=(db-user deploy verify)

if [ "$APPLY" -eq 1 ]; then echo "# MODE: APPLY (executing)"; else echo "# MODE: DRY RUN (nothing is executed; pass --apply to run)"; fi
echo "# project=$PROJECT region=$REGION instance=$INSTANCE service=$SERVICE db=$DB_NAME role=$DB_USER"

run() { echo "\$ $*"; if [ "$APPLY" -eq 1 ]; then eval "$*"; fi; }
note() { echo "# $*"; }

REQUIRED_ENV=(ZER0_SLACK_BOT_TOKEN ZER0_SLACK_SIGNING_SECRET ZER0_DATABASE_PASSWORD ZER0_MCP_TOKEN_TOOLS0 ZER0_SIGNING_KEY)
OPTIONAL_ENV=(ZER0_LLM_BASE_URL ZER0_LLM_MODEL ZER0_LLM_API_KEY
  ZER0_INPUT_PRICE ZER0_OUTPUT_PRICE ZER0_MONTHLY_BUDGET_USD ZER0_AGENT_MAX_STEPS ZER0_DB_POOL_MAX ZER0_ADMIN_TOKEN
  "${MCP_TOKEN_ENV[@]}" "${MCP_USERS_ENV[@]}"
  ZER0_PUBLIC_URL ZER0_GOOGLE_CLIENT_ID ZER0_GOOGLE_CLIENT_SECRET ZER0_SIGNING_KEY_ID
  ZER0_DEFAULT_TENANT ZER0_BOOTSTRAP_OWNERS ZER0_OPERATORS ZER0_OIDC_CLIENTS ZER0_AGENT_LINK_SCOPES "${OIDC_SECRET_ENV[@]}")
FIXED_ENV=("ZER0_DATABASE_URL=jdbc:postgresql://$DB_HOST:5432/$DB_NAME?sslmode=require" "ZER0_DATABASE_USER=$DB_USER"
  "ZER0_AUTO_CREATE_DATABASE=true" "ZER0_MCP_SERVERS=$MCP_SERVERS")
# Taken from Secret Manager (secret = lower-case name with dashes), never from this process's environment.
SECRET_ENV=(ZER0_SLACK_BOT_TOKEN ZER0_SLACK_SIGNING_SECRET ZER0_DATABASE_PASSWORD ZER0_SIGNING_KEY ZER0_LLM_API_KEY
  ZER0_ADMIN_TOKEN ZER0_GOOGLE_CLIENT_SECRET ZER0_MCP_TOKEN_TOOLS0 "${MCP_TOKEN_ENV[@]}" "${OIDC_SECRET_ENV[@]}")
REQUIRED_SECRETS=(ZER0_SLACK_BOT_TOKEN ZER0_SLACK_SIGNING_SECRET ZER0_DATABASE_PASSWORD ZER0_MCP_TOKEN_TOOLS0 ZER0_SIGNING_KEY ZER0_LLM_API_KEY)
# ZER0_LLM_API_KEY is Zer0's router0 service token (secret zer0-router0-api-key); every other secret is the lower-case name.
secret_name() { if [ "$1" = ZER0_LLM_API_KEY ]; then echo zer0-router0-api-key; else echo "$1" | tr '[:upper:]_' '[:lower:]-'; fi; }
DEFAULT_ENV=("ZER0_LLM_BASE_URL=https://api.router0.smalltech.in/v1" "ZER0_LLM_MODEL=claude-sonnet-5-5" "ZER0_INPUT_PRICE=3.00" "ZER0_OUTPUT_PRICE=15.00"
  "ZER0_MONTHLY_BUDGET_USD=50" "ZER0_DB_POOL_MAX=3" "ZER0_PUBLIC_URL=$SERVICE_URL" "ZER0_DEFAULT_TENANT=smalltech"
  "ZER0_AGENT_LINK_SCOPES=inbox0=inbox0:invoices.read")

ENVFILE="<env-file>"
SECRETS_FLAG="<secrets>"
# --set-secrets for every SECRET_ENV whose secret has a value (names only are printed); the required ones must exist.
make_secrets_flag() {
  local missing=() pairs=() v s
  for v in "${SECRET_ENV[@]}"; do
    s="$(secret_name "$v")"
    if secret_ready "$s"; then pairs+=("$v=$s:latest"); fi
  done
  for v in "${REQUIRED_SECRETS[@]}"; do
    [[ " ${pairs[*]} " == *" $v="* ]] || missing+=("$(secret_name "$v")")
  done
  if [ -n "${ZER0_GOOGLE_CLIENT_ID:-}" ] && [[ " ${pairs[*]} " != *" ZER0_GOOGLE_CLIENT_SECRET="* ]]; then
    missing+=("zer0-google-client-secret (identity is on: ZER0_GOOGLE_CLIENT_ID is set)")
  fi
  if [ ${#missing[@]} -gt 0 ]; then echo "ERROR: create these Secret Manager secrets first: ${missing[*]}" >&2; exit 1; fi
  SECRETS_FLAG="$(IFS=,; echo "${pairs[*]}")"
  note "secrets (names only): ${SECRETS_FLAG}"
}
make_env_file() {
  local missing=() v
  for v in "${REQUIRED_ENV[@]}"; do
    [[ " ${SECRET_ENV[*]} " == *" $v "* ]] && continue
    [ -n "${!v:-}" ] || missing+=("$v")
  done
  if [ -z "${ZER0_GOOGLE_CLIENT_ID:-}" ]; then
    note "identity hub off: ZER0_GOOGLE_CLIENT_ID is not set (no Google sign-in; agents' OIDC sign-in cannot complete)"
  fi
  if [ ${#missing[@]} -gt 0 ]; then echo "ERROR: set these environment variables first: ${missing[*]}" >&2; exit 1; fi
  ENVFILE="$(mktemp)"; chmod 600 "$ENVFILE"; trap 'rm -f "$ENVFILE"' EXIT
  python3 -I - "$ENVFILE" "${#DEFAULT_ENV[@]}" "${DEFAULT_ENV[@]}" "${FIXED_ENV[@]}" <<'PY'
import json, os, sys
out, ndefaults, pairs = sys.argv[1], int(sys.argv[2]), sys.argv[3:]
env = {}
for pair in pairs[:ndefaults]:
    k, v = pair.split("=", 1); env[k] = v
names = os.environ.get("REQUIRED_NAMES", "").split() + os.environ.get("OPTIONAL_NAMES", "").split()
secret = set(os.environ.get("SECRET_NAMES", "").split())  # from Secret Manager, never written here
for k in names:
    if k not in secret and os.environ.get(k, ""):
        env[k] = os.environ[k]
for pair in pairs[ndefaults:]:
    k, v = pair.split("=", 1); env[k] = v
json.dump(env, open(out, "w"))
PY
}

step_wif() {
  note "step: wif (one-time, by an IAM admin): lets GitHub Actions of $GITHUB_REPO deploy without a key"
  run "gcloud iam workload-identity-pools providers describe zer0-github --workload-identity-pool github --location global --project $PROJECT >/dev/null 2>&1 || gcloud iam workload-identity-pools providers create-oidc zer0-github --workload-identity-pool github --location global --project $PROJECT --display-name 'zer0 GitHub Actions' --issuer-uri https://token.actions.githubusercontent.com --attribute-mapping 'google.subject=assertion.sub,attribute.repository=assertion.repository,attribute.ref=assertion.ref' --attribute-condition \"assertion.repository=='$GITHUB_REPO' && assertion.ref in [$WIF_BRANCHES]\""
  run "gcloud iam service-accounts add-iam-policy-binding $DEPLOYER_SA --project $PROJECT --role roles/iam.workloadIdentityUser --member 'principalSet://iam.googleapis.com/projects/$PROJECT_NUMBER/locations/global/workloadIdentityPools/github/attribute.repository/$GITHUB_REPO' >/dev/null"
}

step_db_user() {
  note "step: db-user (role only; the app creates database '$DB_NAME' on first boot and owns it); password never printed"
  if [ -z "${ZER0_DATABASE_PASSWORD:-}" ]; then
    note "skipped: the password lives in Secret Manager (zer0-database-password). To rotate it: add a version there, run"
    note "  ZER0_DATABASE_PASSWORD=<new value> deploy/deploy.sh --apply --step db-user, then deploy"
    return 0
  fi
  run "if gcloud sql users list --instance $INSTANCE --project $PROJECT --format='value(name)' | grep -qx $DB_USER; then gcloud sql users set-password $DB_USER --instance $INSTANCE --project $PROJECT --password \"\$ZER0_DATABASE_PASSWORD\"; else gcloud sql users create $DB_USER --instance $INSTANCE --project $PROJECT --password \"\$ZER0_DATABASE_PASSWORD\"; fi"
}

step_deploy() {
  note "step: deploy (Cloud Build from ./Dockerfile, then Cloud Run; one warm instance, request-based CPU, Slack requests held open)"
  for f in .gcloudignore .dockerignore; do
    if grep -qxF '.env' "$f" && grep -qxF '.env.*' "$f"; then note "ok: $f excludes .env and .env.*"; else
      echo "ERROR: $f does not exclude .env / .env.*; refusing to continue" >&2; exit 1; fi
  done
  # The website (web/ = zer0-frontend-web submodule) is built inside the image, so its files must be uploaded.
  if [ "$APPLY" -eq 1 ]; then git submodule update --init --recursive; fi
  if [ -f web/code/package.json ]; then note "ok: website source web/code (zer0-frontend-web $(git -C web rev-parse --short HEAD 2>/dev/null || echo '?'))"
  elif [ "$APPLY" -eq 1 ]; then echo "ERROR: web/code is missing (git submodule update --init --recursive failed?); refusing to continue" >&2; exit 1
  else note "warning: web/code is missing; --apply runs git submodule update --init --recursive first"; fi
  note "MCP servers: $MCP_SERVERS"
  note "OIDC clients (names only): $(echo "$ZER0_OIDC_CLIENTS" | tr -d ' ' | sed 's/=[^;]*//g; s/;/ /g')"
  note "OIDC client secrets (Secret Manager names, optional): $(for v in "${OIDC_SECRET_ENV[@]}"; do printf '%s ' "$(secret_name "$v")"; done)"
  note "env vars (names only): required ${REQUIRED_ENV[*]}; optional ${OPTIONAL_ENV[*]}; fixed ${FIXED_ENV[*]%%=*}"
  if [ "$APPLY" -eq 1 ]; then make_secrets_flag; make_env_file
  else
    local v ready=() pending=()
    for v in "${SECRET_ENV[@]}"; do if secret_ready "$(secret_name "$v")"; then ready+=("$(secret_name "$v")"); else pending+=("$(secret_name "$v")"); fi; done
    note "secrets that would be mounted (names only): ${ready[*]:-none}"
    note "secrets without a value yet (skipped unless required): ${pending[*]:-none}"
  fi
  run "gcloud run deploy $SERVICE --project $PROJECT --region $REGION --source . \\
    --service-account $SA \\
    --allow-unauthenticated --no-default-url --port 8080 \\
    --min-instances 1 --max-instances 1 --timeout 300 --concurrency 20 --cpu 1 --memory 1Gi --cpu-boost \\
    --network default --subnet default --vpc-egress private-ranges-only \\
    --startup-probe 'httpGet.path=/health,httpGet.port=8080,initialDelaySeconds=10,periodSeconds=10,timeoutSeconds=5,failureThreshold=18' \\
    --env-vars-file \"\$ENVFILE\" --set-secrets \"\$SECRETS_FLAG\""
}

step_verify() {
  note "step: verify (read-only)"
  run "curl -fsS -m 60 $SERVICE_URL/health"
  note "Slack app (renamed Zer0): Request URLs $SERVICE_URL/slack/events and $SERVICE_URL/slack/interactions (slack/manifest.yml)"
  run "curl -fsS -m 60 $SERVICE_URL/.well-known/openid-configuration"
  note "Google OAuth client: authorized redirect URI ${ZER0_PUBLIC_URL:-$SERVICE_URL}/auth/google/callback"
}

step_domain() {
  : "${DOMAIN:?set DOMAIN=<name>.smalltech.in, e.g. zer0.smalltech.in (then retire the zer0-frontend-web GitHub Pages site)}"
  note "step: domain: map $DOMAIN to the service, then add CNAME ${DOMAIN%%.*} -> ghs.googlehosted.com. at the DNS provider"
  run "gcloud beta run domain-mappings describe --domain $DOMAIN --region $REGION --project $PROJECT >/dev/null 2>&1 || gcloud beta run domain-mappings create --service $SERVICE --domain $DOMAIN --region $REGION --project $PROJECT"
}

export REQUIRED_NAMES="${REQUIRED_ENV[*]}" OPTIONAL_NAMES="${OPTIONAL_ENV[*]}" SECRET_NAMES="${SECRET_ENV[*]}"
for s in "${STEPS[@]}"; do
  case "$s" in
    wif) step_wif ;; db-user) step_db_user ;; deploy) step_deploy ;; verify) step_verify ;; domain) step_domain ;;
    *) echo "unknown step: $s" >&2; exit 2 ;;
  esac
done
note "done"
