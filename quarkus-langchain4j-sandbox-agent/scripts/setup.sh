#!/usr/bin/env bash
# One-time cluster setup, run by whoever administers the Substrate cluster.
# It provisions everything the agent needs, so that the agent itself can run with a small role:
#   1. builds the sandbox image and pushes it to a registry the cluster can pull from
#   2. applies the WorkerPool that hosts the sandboxes
#   3. creates the atespace and the ActorTemplate (pinned to the image digest)
#   4. creates a ServiceAccount for the agent and gives it the editor role on that atespace only
#
#   ATE_CONTEXT=kind-ate-examples ./scripts/setup.sh
#
# Environment:
#   ATE_CONTEXT   kubeconfig context of the Substrate cluster (required, so this never runs on the wrong one)
#   REGISTRY      where to push the image (default localhost:5001, the registry hack/create-kind-cluster.sh starts)
#   IMAGE_TAG     tag to push (default 0.1)
#   ATESPACE      atespace name (default java-agent)
#   TEMPLATE      template name (default python-sandbox)
#   AGENT_SA_NAMESPACE / AGENT_SA   the agent's ServiceAccount (default ate-users/sandbox-agent)
set -euo pipefail

: "${ATE_CONTEXT:?set ATE_CONTEXT to the kube context of your Substrate cluster}"
REGISTRY="${REGISTRY:-localhost:5001}"
IMAGE_TAG="${IMAGE_TAG:-0.1}"
ATESPACE="${ATESPACE:-java-agent}"
TEMPLATE="${TEMPLATE:-python-sandbox}"
AGENT_SA_NAMESPACE="${AGENT_SA_NAMESPACE:-ate-users}"
AGENT_SA="${AGENT_SA:-sandbox-agent}"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
kc()  { kubectl --context "$ATE_CONTEXT" "$@"; }
ate() { kubectl ate --context "$ATE_CONTEXT" "$@" 2> >(grep -v '^Warning: no --token-file' >&2); }

for tool in docker kubectl envsubst; do
  command -v "$tool" >/dev/null || { echo "missing required tool: $tool" >&2; exit 1; }
done
kubectl ate --help >/dev/null 2>&1 || { echo "the kubectl-ate plugin is not installed (see the README prerequisites)" >&2; exit 1; }

echo "==> Using kube context: $ATE_CONTEXT"
kc get ns ate-system >/dev/null || { echo "ate-system not found: is Agent Substrate installed in this cluster?" >&2; exit 1; }

echo "==> 1/4 Building and pushing the sandbox image to $REGISTRY"
IMAGE_REPO="$REGISTRY/ate-python-sandbox"
docker build -q -t "$IMAGE_REPO:$IMAGE_TAG" "$ROOT/sandbox-image" >/dev/null
# Read the digest from the push output: Substrate pins images by digest, not by tag.
DIGEST="$(docker push "$IMAGE_REPO:$IMAGE_TAG" | awk '/digest: sha256:/ {print $3}')"
[ -n "$DIGEST" ] || { echo "could not read the image digest from docker push" >&2; exit 1; }
export SANDBOX_IMAGE="$IMAGE_REPO@$DIGEST" ATESPACE TEMPLATE AGENT_SA_NAMESPACE AGENT_SA  # for envsubst
echo "    $SANDBOX_IMAGE"

echo "==> 2/4 Applying the WorkerPool"
kc apply -f "$ROOT/manifests/workerpool.yaml"

echo "==> 3/4 Creating the atespace and the ActorTemplate"
if ate get atespace "$ATESPACE" >/dev/null 2>&1; then
  echo "    atespace $ATESPACE already exists"
else
  ate create atespace "$ATESPACE"
fi
if ate get actor-template "$TEMPLATE" -a "$ATESPACE" >/dev/null 2>&1; then
  echo "    template $ATESPACE/$TEMPLATE already exists, leaving it as it is."
  echo "    Templates are immutable. To use the image you just built, delete it first:"
  echo "      kubectl ate --context $ATE_CONTEXT delete actor-template $TEMPLATE -a $ATESPACE"
else
  envsubst < "$ROOT/manifests/actor-template.yaml" | ate create actor-template -f -
  echo -n "    waiting for the golden snapshot"
  for _ in $(seq 1 60); do
    if ate get actor-template "$TEMPLATE" -a "$ATESPACE" -o yaml | grep -q 'goldenTag'; then echo " ... ready"; break; fi
    if ate get actor-template "$TEMPLATE" -a "$ATESPACE" -o yaml | grep -q 'errorMessage'; then
      echo; echo "golden snapshot failed:" >&2; ate get actor-template "$TEMPLATE" -a "$ATESPACE" -o yaml >&2; exit 1
    fi
    echo -n "."; sleep 3
  done
fi

echo "==> 4/4 Creating the agent's identity (editor on atespace $ATESPACE only)"
kc get ns "$AGENT_SA_NAMESPACE" >/dev/null 2>&1 || kc create namespace "$AGENT_SA_NAMESPACE"
kc -n "$AGENT_SA_NAMESPACE" get serviceaccount "$AGENT_SA" >/dev/null 2>&1 || kc -n "$AGENT_SA_NAMESPACE" create serviceaccount "$AGENT_SA"
# "get access-policy" exits 0 even when there is none, so look for bindings.
if ate get access-policy -a "$ATESPACE" -o yaml 2>&1 | grep -q 'bindings'; then
  echo "    an access policy already exists in $ATESPACE; check that it binds user:system:serviceaccount:$AGENT_SA_NAMESPACE:$AGENT_SA"
else
  envsubst < "$ROOT/manifests/agent-access.yaml" | ate create access-policy -a "$ATESPACE" -f -
fi

echo
echo "Done. Next: ATE_CONTEXT=$ATE_CONTEXT ./scripts/credentials.sh, then ./scripts/port-forward.sh in another terminal."
