#!/usr/bin/env bash
# Zer0 hosted deploy: Cloud Run service `zer0` (one instance always on, set in the infra repo: every agent sign-in goes through it; Slack events over HTTP) and a database role on the
# EXISTING Cloud SQL instance (the app creates its database `zer0` at first boot).
#
#   deploy/deploy.sh                 DRY RUN (default): prints every command, executes nothing
#   deploy/deploy.sh --apply         runs them
#   deploy/deploy.sh --step deploy   only one step (repeatable): wif | db-user | deploy | tick | verify | domain
#
# Default steps: db-user deploy tick verify. `wif` (one-time GitHub Actions trust) and `domain` only run when asked.
# Secrets live in Secret Manager (SECRET_ENV below: env name ZER0_FOO_BAR <- secret zer0-foo-bar, mounted with
# --set-secrets) and the service runs as zer0-run, which can read only those (infra repo, SMA-118). Rotate a value by
# adding a secret version and redeploying. Other settings are plain env vars from THIS process's environment (GitHub
# Actions fills them from the `production` environment), written to a private temporary file and never printed.
# Required secrets: zer0-slack-bot-token zer0-slack-signing-secret zer0-database-password
#   zer0-signing-key (Zer0 refuses to start on a non-localhost ZER0_PUBLIC_URL without it), and zer0-router0-api-key
#   (Zer0's router0 token, mounted as ZER0_LLM_API_KEY; the model is called only through router0). Identity hub:
#   zer0-google-client-secret once
#   ZER0_GOOGLE_CLIENT_ID is set.
# SMA-202: Zer0's GitHub App. GitHub variables ZER0_GITHUB_APP_ID, ZER0_GITHUB_APP_SLUG, ZER0_GITHUB_CLIENT_ID; secrets
#   zer0-github-app-key (the app's private key, PEM) and zer0-github-client-secret, mounted once they have a value.
# SMA-190: zer0-google-connections-key (base64 of 32 random bytes) encrypts people's Google connections; mounted once
#   it has a value. Without it, Google is not offered to agents.
# Phase 8: zer0-tick-token (mounted as ZER0_TICK_TOKEN), the bearer of POST /internal/tick; the `tick` step creates or
#   updates the Cloud Scheduler job zer0-tick (every 15 minutes) with it. Without that secret the step is skipped and
#   /internal/tick answers 404 (no purge, no brief refreshes).
# Optional per agent in src/main/resources/agents.json (deploys without them; the agent is simply not called / its
#   secret is managed on the admin page): zer0-mcp-token-<agent> and zer0-oidc-secret-<agent>.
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
# The agents come from the registry, src/main/resources/agents.json (spec/agent-standard.md): Zer0 reads it at start
# (MCP servers, sign-in clients, agent-link scopes). The deploy only needs the names, to mount each agent's secrets:
# zer0-mcp-token-<name> (only for an agent with an MCP URL) and zer0-oidc-secret-<name>, when they have a value.
AGENTS_FILE="$(dirname "$0")/../src/main/resources/agents.json"
REGISTRY_AGENTS=($(jq -r '.agents[].name' "$AGENTS_FILE"))
MCP_REGISTRY_AGENTS=($(jq -r '.agents[] | select(.mcp != null) | .name' "$AGENTS_FILE"))
[ ${#REGISTRY_AGENTS[@]} -gt 0 ] || { echo "ERROR: no agents in $AGENTS_FILE" >&2; exit 1; }
upper() { echo "$1" | tr '[:lower:]-' '[:upper:]_'; }
MCP_TOKEN_ENV=() OIDC_SECRET_ENV=()
for a in "${MCP_REGISTRY_AGENTS[@]}"; do MCP_TOKEN_ENV+=("ZER0_MCP_TOKEN_$(upper "$a")"); done
for a in "${REGISTRY_AGENTS[@]}"; do OIDC_SECRET_ENV+=("ZER0_OIDC_SECRET_$(upper "$a")"); done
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
# The deployed commit, shown by /health (spec/agent-standard.md section 4).
ZER0_VERSION="$(git -C "$(dirname "$0")/.." rev-parse --short HEAD 2>/dev/null || echo dev)"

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
[ ${#STEPS[@]} -eq 0 ] && STEPS=(db-user deploy tick verify)

if [ "$APPLY" -eq 1 ]; then echo "# MODE: APPLY (executing)"; else echo "# MODE: DRY RUN (nothing is executed; pass --apply to run)"; fi
echo "# project=$PROJECT region=$REGION instance=$INSTANCE service=$SERVICE db=$DB_NAME role=$DB_USER"

run() { echo "\$ $*"; if [ "$APPLY" -eq 1 ]; then eval "$*"; fi; }
note() { echo "# $*"; }

REQUIRED_ENV=(ZER0_SLACK_BOT_TOKEN ZER0_SLACK_SIGNING_SECRET ZER0_DATABASE_PASSWORD ZER0_SIGNING_KEY)
OPTIONAL_ENV=(ZER0_LLM_BASE_URL ZER0_LLM_MODEL ZER0_LLM_API_KEY
  ZER0_INPUT_PRICE ZER0_OUTPUT_PRICE ZER0_MONTHLY_BUDGET_USD ZER0_AGENT_MAX_STEPS ZER0_DB_POOL_MAX ZER0_ADMIN_TOKEN ZER0_NO_CONFIRM_TOOLS
  ZER0_MESSAGE_RETENTION_DAYS ZER0_BACKGROUND_BUDGET_USD ZER0_TICK_TOKEN
  "${MCP_TOKEN_ENV[@]}"
  ZER0_PUBLIC_URL ZER0_GOOGLE_CLIENT_ID ZER0_GOOGLE_CLIENT_SECRET ZER0_SIGNING_KEY_ID
  ZER0_DEFAULT_TENANT ZER0_BOOTSTRAP_OWNERS ZER0_OPERATORS ZER0_OIDC_CLIENTS ZER0_AGENT_LINK_SCOPES "${OIDC_SECRET_ENV[@]}"
  ZER0_GITHUB_APP_ID ZER0_GITHUB_APP_SLUG ZER0_GITHUB_CLIENT_ID ZER0_GITHUB_APP_KEY ZER0_GITHUB_CLIENT_SECRET
  ZER0_GOOGLE_CONNECTIONS_KEY ZER0_FIGMA_CONNECTIONS_KEY ZER0_LINKEDIN_CONNECTIONS_KEY ZER0_LINKEDIN_VERSION)
FIXED_ENV=("ZER0_DATABASE_URL=jdbc:postgresql://$DB_HOST:5432/$DB_NAME?sslmode=require" "ZER0_DATABASE_USER=$DB_USER"
  "ZER0_AUTO_CREATE_DATABASE=true" "ZER0_VERSION=$ZER0_VERSION"
  # SMA-190: Zer0's keyless Workspace delegation identity (infra: zer0-workspace; output zer0_workspace_client_id).
  "ZER0_GOOGLE_WORKSPACE_SA=zer0-workspace@$PROJECT.iam.gserviceaccount.com"
  "ZER0_GOOGLE_WORKSPACE_CLIENT_ID=${ZER0_GOOGLE_WORKSPACE_CLIENT_ID:-118295084311257856308}")
# Taken from Secret Manager (secret = lower-case name with dashes), never from this process's environment.
SECRET_ENV=(ZER0_SLACK_BOT_TOKEN ZER0_SLACK_SIGNING_SECRET ZER0_DATABASE_PASSWORD ZER0_SIGNING_KEY ZER0_LLM_API_KEY
  ZER0_ADMIN_TOKEN ZER0_GOOGLE_CLIENT_SECRET ZER0_TICK_TOKEN "${MCP_TOKEN_ENV[@]}" "${OIDC_SECRET_ENV[@]}"
  ZER0_GITHUB_APP_KEY ZER0_GITHUB_CLIENT_SECRET ZER0_GOOGLE_CONNECTIONS_KEY ZER0_FIGMA_CONNECTIONS_KEY ZER0_LINKEDIN_CONNECTIONS_KEY)
REQUIRED_SECRETS=(ZER0_SLACK_BOT_TOKEN ZER0_SLACK_SIGNING_SECRET ZER0_DATABASE_PASSWORD ZER0_SIGNING_KEY ZER0_LLM_API_KEY)
# ZER0_LLM_API_KEY is Zer0's router0 service token (secret zer0-router0-api-key); every other secret is the lower-case name.
secret_name() { if [ "$1" = ZER0_LLM_API_KEY ]; then echo zer0-router0-api-key; else echo "$1" | tr '[:upper:]_' '[:lower:]-'; fi; }
DEFAULT_ENV=("ZER0_LLM_BASE_URL=https://api.router0.smalltech.in/v1" "ZER0_LLM_MODEL=claude-haiku-5-5" "ZER0_INPUT_PRICE=1.00" "ZER0_OUTPUT_PRICE=5.00"
  "ZER0_MONTHLY_BUDGET_USD=50" "ZER0_BACKGROUND_BUDGET_USD=50" "ZER0_MESSAGE_RETENTION_DAYS=0" "ZER0_DB_POOL_MAX=3" "ZER0_PUBLIC_URL=$SERVICE_URL" "ZER0_DEFAULT_TENANT=smalltech")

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
  note "step: deploy (Cloud Build from ./Dockerfile, then Cloud Run; one warm instance whose minimum is set in the infra repo, request-based CPU, Slack requests held open)"
  for f in .gcloudignore .dockerignore; do
    if grep -qxF '.env' "$f" && grep -qxF '.env.*' "$f"; then note "ok: $f excludes .env and .env.*"; else
      echo "ERROR: $f does not exclude .env / .env.*; refusing to continue" >&2; exit 1; fi
  done
  # The website (web/ = zer0-frontend-web submodule) is built inside the image, so its files must be uploaded.
  if [ "$APPLY" -eq 1 ]; then git submodule update --init --recursive; fi
  if [ -f web/code/package.json ]; then note "ok: website source web/code (zer0-frontend-web $(git -C web rev-parse --short HEAD 2>/dev/null || echo '?'))"
  elif [ "$APPLY" -eq 1 ]; then echo "ERROR: web/code is missing (git submodule update --init --recursive failed?); refusing to continue" >&2; exit 1
  else note "warning: web/code is missing; --apply runs git submodule update --init --recursive first"; fi
  note "agents (registry $AGENTS_FILE): ${REGISTRY_AGENTS[*]}; with MCP: ${MCP_REGISTRY_AGENTS[*]}"
  [ -n "${ZER0_OIDC_CLIENTS:-}" ] && note "ZER0_OIDC_CLIENTS adds/overrides sign-in clients (names only): $(echo "$ZER0_OIDC_CLIENTS" | tr -d ' ' | sed 's/=[^;]*//g; s/;/ /g')"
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
    --min-instances default --max-instances 1 --timeout 300 --concurrency 20 --cpu 1 --memory 1Gi --cpu-boost \\
    --network default --subnet default --vpc-egress private-ranges-only \\
    --startup-probe 'httpGet.path=/health,httpGet.port=8080,initialDelaySeconds=10,periodSeconds=10,timeoutSeconds=5,failureThreshold=18' \\
    --env-vars-file \"\$ENVFILE\" --set-secrets \"\$SECRETS_FLAG\""
}

step_tick() {
  local job=zer0-tick secret=zer0-tick-token
  note "step: tick: Cloud Scheduler job $job, every 15 minutes, POST $SERVICE_URL/internal/tick with the bearer from secret $secret"
  if ! secret_ready "$secret"; then
    note "skipped: secret $secret has no value yet (create it: openssl rand -hex 32 | gcloud secrets versions add $secret --data-file=-, then deploy so the service mounts it)"
    return 0
  fi
  # The job already exists: leave it (and its bearer) alone. The GitHub deployer may read secret names, never values,
  # so only someone who can read the secret (a project owner) creates or re-keys the job.
  if [ "$APPLY" -eq 1 ] && gcloud scheduler jobs describe "$job" --project "$PROJECT" --location "$REGION" >/dev/null 2>&1; then
    note "job $job exists; unchanged (to re-key it after rotating $secret, run this step as a project owner after deleting the job)"
    return 0
  fi
  # The token is read inside the executed command only; it is never printed (the echoed command shows the \$(...)).
  # A failed read must stop the step: before, an unreadable secret let the step report success with no job.
  local common="--project $PROJECT --location $REGION --schedule '*/15 * * * *' --time-zone UTC --uri $SERVICE_URL/internal/tick --http-method POST --attempt-deadline 300s"
  run "tok=\$(gcloud secrets versions access latest --secret $secret --project $PROJECT) || { echo 'cannot read secret $secret: create the job as a project owner (deploy/deploy.sh --apply --step tick)' >&2; exit 1; }; gcloud scheduler jobs create http $job $common --headers \"Authorization=Bearer \$tok\" >/dev/null || exit 1"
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
    wif) step_wif ;; db-user) step_db_user ;; deploy) step_deploy ;; tick) step_tick ;; verify) step_verify ;;
    domain) step_domain ;;
    *) echo "unknown step: $s" >&2; exit 2 ;;
  esac
done
note "done"
