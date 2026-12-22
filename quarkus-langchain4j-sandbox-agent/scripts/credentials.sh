#!/usr/bin/env bash
# Writes the two files the agent needs to talk to ate-api into .ate/:
#   ca.pem  the CA that signed ate-api-server's certificate (the "servicedns" trust bundle)
#   token   a short-lived bearer token for the agent's ServiceAccount
# Run it again to refresh the token. The agent re-reads the file on every call, so it needs no restart.
#
#   ATE_CONTEXT=kind-ate-examples ./scripts/credentials.sh
set -euo pipefail

: "${ATE_CONTEXT:?set ATE_CONTEXT to the kube context of your Substrate cluster}"
AGENT_SA_NAMESPACE="${AGENT_SA_NAMESPACE:-ate-users}"
AGENT_SA="${AGENT_SA:-sandbox-agent}"
TOKEN_DURATION="${TOKEN_DURATION:-8h}"
OUT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/.ate"

command -v jq >/dev/null || { echo "missing required tool: jq" >&2; exit 1; }
mkdir -p "$OUT"

kubectl --context "$ATE_CONTEXT" get clustertrustbundles -l podcert.ate.dev/canarying=live -o json \
  | jq -r '.items[] | select(.spec.signerName == "servicedns.podcert.ate.dev/identity") | .spec.trustBundle' \
  > "$OUT/ca.pem"
[ -s "$OUT/ca.pem" ] || { echo "no servicedns trust bundle found: is Agent Substrate installed?" >&2; exit 1; }

# The audience must be one that ate-api's "kubernetes" JWT provider accepts.
( umask 077; kubectl --context "$ATE_CONTEXT" -n "$AGENT_SA_NAMESPACE" create token "$AGENT_SA" \
    --audience api.ate-system.svc --duration "$TOKEN_DURATION" > "$OUT/token" )

echo "wrote $OUT/ca.pem and $OUT/token (token valid for $TOKEN_DURATION)"
