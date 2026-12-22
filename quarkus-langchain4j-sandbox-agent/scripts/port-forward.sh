#!/usr/bin/env bash
# Forwards ate-api-server to localhost:8443. Leave it running in its own terminal.
# ate-api is not exposed outside the cluster, so this is how a process on your laptop reaches it.
#
# kubectl port-forward exits with "lost connection to pod" when a client closes a connection
# abruptly, so this restarts it. Stop it with Ctrl-C.
#
#   ATE_CONTEXT=kind-ate-examples ./scripts/port-forward.sh
set -euo pipefail

: "${ATE_CONTEXT:?set ATE_CONTEXT to the kube context of your Substrate cluster}"
LOCAL_PORT="${LOCAL_PORT:-8443}"
echo "Forwarding svc/api in ate-system to localhost:$LOCAL_PORT (context $ATE_CONTEXT)"
while true; do
  kubectl --context "$ATE_CONTEXT" -n ate-system port-forward svc/api "$LOCAL_PORT:443" || true
  echo "port-forward ended, restarting in 1s" >&2
  sleep 1
done
