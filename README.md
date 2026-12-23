# Agent Substrate examples

Worked examples for [Agent Substrate](https://github.com/agent-substrate/substrate), the open source runtime that runs sandboxed agents on Kubernetes. Each example is self-contained and comes with the manifests, scripts, and commands to run it.

## Examples

| Example | What it shows | Versions |
| :--- | :--- | :--- |
| [`quarkus-langchain4j-sandbox-agent`](quarkus-langchain4j-sandbox-agent/) | A Java agent (Quarkus and LangChain4j) that runs the code it generates in Agent Substrate sandboxes. It runs on your laptop and manages the sandboxes through the `ate-api` gRPC API: one actor per chat session, suspend when idle with Python state kept in a memory snapshot, resume in about 100 ms, crash recovery with revert, and an agent identity limited to one atespace | Substrate v1.0.1 and v1.1.0, Quarkus 3.40.2, quarkus-langchain4j 1.15.1 |

## Prerequisites

Every example needs a Kubernetes cluster that runs Agent Substrate, and the `kubectl-ate` plugin. An example's own README lists anything else it needs, such as API keys.

On your machine: `kubectl`, `docker`, `jq`, [`kind`](https://kind.sigs.k8s.io/) and [Go](https://go.dev/doc/install) (the installer is a Go program).

### Install Agent Substrate on kind

This is the [Substrate quickstart](https://github.com/agent-substrate/substrate/blob/v1.0.1/docs/get-started/quickstart.md) with two changes: it installs the **published v1.0.1 images** instead of building them from source, and it uses a cluster name of its own, so it does not touch other `kind` clusters. It takes about two minutes on a laptop.

```bash
git clone https://github.com/agent-substrate/substrate.git
cd substrate
git checkout v1.0.1

# A kind cluster and a local registry on localhost:5001
KIND_CLUSTER_NAME=ate-examples hack/create-kind-cluster.sh

# The control plane, from the release images. Only the gVisor sandbox class, which needs no KVM.
export ATE_INSTALL_KIND=true
go run ./cmd/ate-setup deploy ate-system \
  --kind --kind-cluster-name ate-examples --context kind-ate-examples \
  --sandbox-classes=gvisor \
  --image-repo ghcr.io/agent-substrate/substrate --image-tag v1.0.1 \
  --credential-provider='{"name":"k8s.io"}' \
  --ingress-allowed-spiffe-ids=spiffe://cluster.local/ns/ate-system/sa/atenet-client

kubectl --context kind-ate-examples -n ate-system get pods    # all Running
```

To install the latest release instead, use `v1.1.0` in place of `v1.0.1` in the commands in this section. The examples run on both.

`hack/create-kind-cluster.sh` switches your current `kubectl` context to the new cluster. Every command in these examples passes the context explicitly, so you can switch back.

`--ingress-allowed-spiffe-ids` matters: the router lets no client reach an actor unless its SPIFFE ID is listed, and `kubectl ate proxy actor` presents the one in this flag.

This is a **development install**. `ate-setup` makes the shared `ate-client` ServiceAccount a global owner so the demos work, and it warns about it. Do not use this setup for a shared cluster. The examples avoid `ate-client` where they can.

### Install `kubectl-ate`

Download the binary for your platform from the release and check its checksum:

```bash
V=v1.0.1
OS=$(uname -s | tr '[:upper:]' '[:lower:]')
ARCH=$(uname -m | sed 's/x86_64/amd64/; s/aarch64/arm64/')
curl -fsSLO https://github.com/agent-substrate/substrate/releases/download/$V/kubectl-ate-$OS-$ARCH
curl -fsSLO https://github.com/agent-substrate/substrate/releases/download/$V/kubectl-ate-$OS-$ARCH.sha256
shasum -a 256 -c kubectl-ate-$OS-$ARCH.sha256
chmod +x kubectl-ate-$OS-$ARCH
sudo mv kubectl-ate-$OS-$ARCH /usr/local/bin/kubectl-ate

kubectl ate --version
```

Put it on your `PATH` under the name `kubectl-ate`. `kubectl` then runs it as `kubectl ate`. Flags such as `--context` go **after** `ate`: `kubectl ate --context kind-x get actors -A`. `kubectl --context kind-x ate ...` fails.

### Tear down

```bash
kind delete cluster --name ate-examples
```

The local registry container `kind-registry` is shared. Remove it with `docker rm -f kind-registry` only if nothing else uses it.

## How the examples are organized

- Each example lives in its own folder with its own `README.md`, and you can run it without the rest of the repo.
- Each README lists the versions it uses. Agent Substrate is young and changes often, so versions are pinned per example and not for the whole repo. Check the [Substrate docs](https://github.com/agent-substrate/substrate/tree/main/docs) for current ones.

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
