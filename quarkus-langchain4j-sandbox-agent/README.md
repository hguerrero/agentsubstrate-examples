# A Quarkus and LangChain4j agent that runs its code in Agent Substrate sandboxes

An AI agent written in Java that runs the code it generates inside [Agent Substrate](https://github.com/agent-substrate/substrate) sandboxes, and manages those sandboxes through the `ate-api` control plane. It is part of [agentsubstrate-examples](../README.md).

The agent is a [Quarkus](https://quarkus.io) service with [LangChain4j](https://docs.langchain4j.dev). The model gets four tools (run Python, run a shell command, write a file, read a file). The agent never runs that code itself. Each chat session gets its own sandbox, which is an actor, and the agent creates, resumes, suspends and deletes it through the `ate-api` gRPC API. The agent runs on your laptop. It needs no pod in the cluster and no cluster-admin role.

## What you get

- **One sandbox per conversation.** The session id maps to an actor name. A second session gets a different actor and cannot see the first one's variables or files.
- **State that survives idle time.** The Python interpreter inside the sandbox keeps its variables. When a conversation goes quiet, the agent suspends the actor. A MEMORY snapshot keeps the process, so the next message resumes the same interpreter with the same variables, in about 100 ms. The agent can even restart in between.
- **No idle cost.** A suspended sandbox holds no worker. A pool of two workers serves many more sandboxes than it has pods.
- **Crash recovery.** If generated code kills the sandbox process, the agent reverts the actor to its last snapshot and tells the model what was lost.
- **A small role.** The agent runs as a ServiceAccount that is `editor` on one atespace. It cannot create atespaces, see other atespaces, or touch workers.

## How it works

```mermaid
flowchart LR
    user["you<br/>curl or chat.sh"] -->|"POST /chat/{session}"| agent

    subgraph laptop["Your laptop"]
        agent["Quarkus agent<br/>LangChain4j tools +<br/>SandboxManager"]
        proxy["kubectl ate proxy actor<br/>one per sandbox"]
    end

    agent <-->|"prompt, tool calls"| llm["LLM"]
    agent -->|"gRPC, bearer token<br/>create / resume / suspend /<br/>revert / delete"| api
    agent -->|"HTTP POST /exec"| proxy

    subgraph cluster["Kubernetes cluster with Agent Substrate"]
        api["ate-api-server"]
        router["atenet-router"]
        subgraph pool["WorkerPool (gVisor)"]
            a1["actor sbx-alice<br/>Python server"]
            a2["actor sbx-bob<br/>Python server"]
        end
    end

    proxy -->|"mTLS CONNECT"| router --> a1
    api -.->|"places actors on workers"| pool
```

There are two paths, and they use different credentials:

- **Control plane: `ate-api` over gRPC.** Lifecycle calls. The agent authenticates with a bearer token for its ServiceAccount. Substrate does not expose `ate-api` outside the cluster, so you port-forward it.
- **Data plane: the router.** Running code means sending HTTP to the process inside the actor, and `ate-api` has no call for that. Traffic goes through `atenet-router`, which admits only clients that hold an allowed SPIFFE certificate. `kubectl ate proxy actor` gets that certificate and forwards a local port. The agent starts one proxy per sandbox and sends its requests to that port.

### What maps to what

| In the agent | In Substrate |
| :--- | :--- |
| A chat session | An `Actor`, named `sbx-<session>-<hash>` |
| The sandbox image and its size | An `ActorTemplate`, with the image pinned by digest |
| "Run this code" | `POST /exec` to a Python server inside the actor, through the router |
| Idle for 60 s | `SuspendActor`: memory and disk go to a snapshot and the worker is freed |
| The next message | `ResumeActor`: the snapshot is restored onto a warm worker |
| Idle for 30 minutes | `DeleteActor`: the actor and its snapshot are removed |
| The sandbox died | `RevertActor`, then `ResumeActor` |
| What the agent may do | An atespace `editor` role in an access policy |

## Layout

| Path | What it is |
| :--- | :--- |
| `src/main/java/.../substrate/` | `AteApi`: a typed client for the `ate-api` gRPC calls the agent uses. `SubstrateConfig`: settings |
| `src/main/java/.../sandbox/` | `SandboxManager`: the lifecycle. `ActorProxy`: the data-plane route. `SandboxClient`: HTTP to the sandbox |
| `src/main/java/.../agent/` | `CodingAgent`: the LangChain4j AI service. `SandboxTools`: the tools the model can call |
| `src/main/java/.../api/` | `AgentResource`: the REST API |
| `src/main/proto/ateapi.proto` | The Substrate API, copied unmodified from tag `v1.0.1`. Maven generates the Java stubs from it |
| `sandbox-image/` | The sandbox: `server.py` (a stateful code-execution server) and its `Dockerfile` |
| `manifests/` | `workerpool.yaml`, `actor-template.yaml`, `agent-access.yaml` |
| `scripts/setup.sh` | One-time cluster setup: image, pool, atespace, template, agent identity |
| `scripts/credentials.sh`, `scripts/port-forward.sh` | What the agent needs to reach `ate-api` |
| `scripts/chat.sh` | A small chat client |

## Prerequisites

- A cluster with Agent Substrate installed, and the `kubectl-ate` plugin. See [the repo README](../README.md#prerequisites).
- On your machine: Java 17 or later, Docker, `kubectl`, `jq`, and `envsubst` (part of `gettext`). The Maven wrapper is included, so you do not need Maven. The first build downloads about 480 MB of dependencies.
- An [Anthropic API key](https://console.anthropic.com/) in `ANTHROPIC_API_KEY`. To use another model provider, swap the `quarkus-langchain4j-anthropic` extension in `pom.xml` and the `quarkus.langchain4j.*` properties.

## Quickstart

The commands use the context `kind-ate-examples` from the repo README. Use your own context name. Run everything from this directory.

### 1. Set up the cluster

An administrator does this once. It builds the sandbox image, pushes it to a registry the cluster can pull from, and provisions everything the agent needs:

```bash
export ATE_CONTEXT=kind-ate-examples
./scripts/setup.sh
```

The script does four things, which you can also do by hand:

1. Build `sandbox-image/` and push it. Substrate needs the image **pinned by digest**, so the script reads the digest from the push output. `REGISTRY` defaults to `localhost:5001`, the registry that `hack/create-kind-cluster.sh` starts. For another cluster, set `REGISTRY` to one its nodes can pull from.
2. Apply `manifests/workerpool.yaml`. `WorkerPool` is a Kubernetes CRD.
3. Create the atespace `java-agent` and the `python-sandbox` template from `manifests/actor-template.yaml`, and wait for the template's golden snapshot. `ActorTemplate` is **not** a CRD. It goes through the ate API.
4. Create the ServiceAccount `ate-users/sandbox-agent` and give it `editor` on the `java-agent` atespace only (`manifests/agent-access.yaml`).

### 2. Connect

The agent needs the CA that signed `ate-api-server`'s certificate, a token, and a route to the API. In one terminal:

```bash
export ATE_CONTEXT=kind-ate-examples
./scripts/credentials.sh      # writes .ate/ca.pem and .ate/token (valid 8 hours)
./scripts/port-forward.sh     # leave it running: svc/api -> localhost:8443
```

The agent reads the token file on every call. To refresh an expired token, run `credentials.sh` again. The agent needs no restart.

### 3. Run the agent

In a second terminal:

```bash
export ANTHROPIC_API_KEY=...
export SUBSTRATE_KUBE_CONTEXT=kind-ate-examples   # the context kubectl ate proxy should use
./mvnw package
java -jar target/quarkus-app/quarkus-run.jar
```

### 4. Try it

```bash
./scripts/chat.sh alice
```

```text
you> Use the sandbox to compute the sum of the first 50 prime numbers.
agent> The sum of the first 50 primes is **5117**. The 50th prime is 229.
         [sandbox sbx-alice-2bd806c9: RUNNING]

you> Create a pandas DataFrame called df with columns name and score: ann 81, bob 92, cy 77, dee 88. Tell me the mean score.
agent> The mean score is **84.5**. I created `df`, and it is still available in the Python session.
```

Now wait 60 seconds. The agent suspends the sandbox because the session is idle. In another terminal:

```bash
kubectl ate --context kind-ate-examples get actors -a java-agent
# sbx-alice-2bd806c9   java-agent/python-sandbox   ACTOR_STATE_SUSPENDED   <none>
```

Then ask a follow-up in the same session:

```text
you> Who has the highest score in df, and what is the median?
agent> bob has the highest score, 92. The median score is 84.5.
```

The sandbox resumed from its snapshot in about 100 ms, and `df` was still there. The agent log shows each step:

```text
suspending sbx-alice-2bd806c9, idle for 15s
sandbox sbx-alice-2bd806c9 resumed in 96 ms
```

To see that sessions are isolated, run `./scripts/chat.sh bob` and ask it to `print(df)`. It gets a `NameError`.

You can also drive the lifecycle without a model:

```bash
curl -s localhost:8080/sandboxes
curl -s -X POST localhost:8080/sandboxes/demo/exec -H 'content-type: application/json' \
     -d '{"language":"python","code":"x = 41\nprint(x)"}'
curl -s -X POST localhost:8080/sandboxes/demo/suspend
curl -s -X POST localhost:8080/sandboxes/demo/exec -H 'content-type: application/json' \
     -d '{"code":"x += 1\nprint(x)"}'          # resumes it. Prints 42
curl -s localhost:8080/sandboxes/demo/status    # the same pid and boot time as before the suspend
curl -s -X DELETE localhost:8080/sandboxes/demo
```

### 5. Clean up

Stop the agent with Ctrl-C. It suspends its running sandboxes before it exits. To delete every sandbox and the example's resources:

```bash
for s in $(kubectl ate --context "$ATE_CONTEXT" get actors -a java-agent -o json | jq -r '.actors[].metadata.name'); do
  kubectl ate --context "$ATE_CONTEXT" delete actor "$s" -a java-agent
done
kubectl ate --context "$ATE_CONTEXT" delete actor-template python-sandbox -a java-agent
kubectl ate --context "$ATE_CONTEXT" delete atespace java-agent
kubectl --context "$ATE_CONTEXT" delete -f manifests/workerpool.yaml
kubectl --context "$ATE_CONTEXT" delete namespace ate-users
```

## The sandbox lifecycle

`SandboxManager` is the part to read if you build your own orchestrator. It keeps one rule: **everything it does to an actor is a call to `ate-api`.**

| Event | What the agent does | Typical time on `kind` |
| :--- | :--- | :--- |
| First code run in a session | `CreateActor` (the actor starts `SUSPENDED`, seeded from the template's golden snapshot), then `ResumeActor`, then opens a route | Create and resume 100 to 200 ms, route 650 ms, 1.0 s from request to result |
| Later run | `ResumeActor` is a no-op if the actor is `RUNNING` | 30 to 40 ms |
| Session idle for 60 s | `SuspendActor` with `DURABILITY_MODE_SYNCHRONOUS`, so the snapshot is in object storage and a node loss cannot lose it | 110 to 180 ms |
| Run after a suspend | `ResumeActor`, then the run | Resume 60 to 140 ms |
| Session idle for 30 minutes | `DeleteActor` | |
| Agent restarts | At startup it lists the `sbx-` actors in its atespace. The actor name derives from the session id, so a session finds its sandbox again | Variables survived an agent restart |
| Agent stops | Running sandboxes are suspended | |
| Code kills the sandbox process | `RevertActor`, then `ResumeActor`. The call fails with a message for the model, and the code is **not** retried | 135 ms |

### Crash recovery

When only the process inside an actor dies, for example after `os._exit(1)` in generated code, the actor stays `RUNNING` and the router answers 503. The agent treats a 5xx or a dropped connection as an unhealthy sandbox. It calls `RevertActor` (which accepts a `RUNNING` actor), resumes the actor, and reports to the model:

> The sandbox stopped responding while running this code, so it was restored to its last snapshot. Variables and files created since then are gone. The code may have crashed it, for example by exiting the interpreter or running out of memory.

Revert goes back to the **last snapshot**, which is the last idle suspend. A model that worked for twenty steps and then crashed the interpreter loses all twenty. Set `SANDBOX_CHECKPOINT_EVERY_RUN=true` to snapshot after every successful run (a suspend and a resume, about 0.2 s). A crash then loses one run. It is off by default because it adds that cost to every call.

## Security

- **The agent's role.** The ServiceAccount is `editor` on the `java-agent` atespace. It can create, resume, suspend and delete actors there. It is denied `CreateAtespace` and `ListActors` across atespaces.
- **The model's reach.** The model sees four tools and nothing else. It never sees the session id, which LangChain4j injects with `@ToolMemoryId`, so it cannot address another session's sandbox. It never holds a token for `ate-api`.
- **Inside the sandbox.** The code runs in a gVisor sandbox as uid 10001 with no capabilities, and it cannot write to system directories such as `/usr`. Its working directory is `/workspace`. It has **no network**: DNS fails, because an actor has no egress until you attach an egress policy. Generated code cannot call out, and that is also why the image carries `numpy` and `pandas` already.
- **Tokens.** The token is short-lived. Do not use the shared `ate-client` token, which is a global owner on a default install.
- **The data plane needs more than a token.** `kubectl ate proxy actor` mints a client certificate through a `PodCertificateRequest`, so the person or process that runs the agent needs a kubeconfig that may create those in `ate-system`. That fits a laptop. For a production service, put a reverse proxy that authenticates to the router in front of the actors, as the [Substrate docs](https://github.com/agent-substrate/substrate/blob/v1.0.1/docs/reference/api-guide.md#workload-connectivity) describe, and replace `ActorProxy` with an HTTP client for it.

## Configuration

Every setting is in `src/main/resources/application.properties`, and these have an environment variable:

| Variable | Default | What it does |
| :--- | :--- | :--- |
| `ANTHROPIC_API_KEY` | none | Model API key |
| `ANTHROPIC_MODEL` | `claude-sonnet-5-5` | Model |
| `SUBSTRATE_KUBE_CONTEXT` | current context | Context for `kubectl ate proxy actor` |
| `SUBSTRATE_API_TARGET` | `localhost:8443` | Where `ate-api` is (the port-forward) |
| `SUBSTRATE_API_CA_FILE` | `.ate/ca.pem` | Trust bundle for `ate-api`'s certificate |
| `SUBSTRATE_API_TOKEN_FILE` | `.ate/token` | Bearer token, read on every call |
| `SUBSTRATE_ATESPACE` | `java-agent` | Atespace for the sandboxes |
| `SUBSTRATE_TEMPLATE` | `python-sandbox` | Template for new sandboxes |
| `SANDBOX_IDLE_SUSPEND` | `60s` | Idle time before a sandbox is suspended |
| `SANDBOX_IDLE_DELETE` | `30m` | Idle time before a sandbox is deleted |
| `SANDBOX_CHECKPOINT_EVERY_RUN` | `false` | Snapshot after each successful run |

## REST API

| Endpoint | What it does |
| :--- | :--- |
| `POST /chat/{session}` | Send a text message to the agent. Returns `{reply, sandbox}` |
| `GET /sandboxes` | Every sandbox in the atespace, from `ate-api` |
| `GET /sandboxes/{session}` | One sandbox's actor state |
| `GET /sandboxes/{session}/status` | The sandbox server's pid, uptime, run counts and variables. Wakes the sandbox |
| `POST /sandboxes/{session}/exec` | Run `{"language": "python" or "shell", "code": "..."}` with no model involved |
| `POST /sandboxes/{session}/suspend`, `.../resume` | Drive the lifecycle by hand |
| `DELETE /sandboxes/{session}` | Delete the sandbox and its snapshot |

Session ids match `[A-Za-z0-9._-]{1,64}`.

## Versions

| Component | Version |
| :--- | :--- |
| Agent Substrate | v1.0.1 and v1.1.0, release images, gVisor sandbox class |
| `kubectl-ate` | v1.0.0 (works against both servers) |
| Kubernetes | `kind` v0.33.0, node v1.37.0, one node |
| Java | 17.0.20 (Temurin) |
| Quarkus, quarkus-langchain4j | 3.40.2, 1.15.1 (LangChain4j 1.23.0) |
| gRPC, protobuf | 1.81.0, 4.35.0 |
| Model | `claude-sonnet-5-5` |
| Host | macOS, arm64 |
