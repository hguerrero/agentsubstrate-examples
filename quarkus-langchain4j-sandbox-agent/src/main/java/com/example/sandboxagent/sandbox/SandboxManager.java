package com.example.sandboxagent.sandbox;

import com.example.sandboxagent.substrate.ActorInfo;
import com.example.sandboxagent.substrate.ActorInfo.State;
import com.example.sandboxagent.substrate.ActorInfo.TemplateInfo;
import com.example.sandboxagent.substrate.AteApi;
import com.example.sandboxagent.substrate.AteApiException;
import com.example.sandboxagent.substrate.SubstrateConfig;
import com.fasterxml.jackson.databind.JsonNode;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import org.jboss.logging.Logger;

/**
 * Gives each chat session its own sandbox and manages that sandbox's life on Substrate.
 *
 * <p>A sandbox is an actor. Its life, as this class drives it:
 *
 * <ol>
 *   <li><b>create</b> the first time a session runs code. The actor starts SUSPENDED, seeded from
 *       the template's golden snapshot, so it costs no worker yet;
 *   <li><b>resume</b> before each run. That puts it on a warm worker in a fraction of a second;
 *   <li><b>run</b> the code, through the router, in the actor's long-lived process;
 *   <li><b>suspend</b> when the session goes quiet. Memory and disk are snapshotted and the worker
 *       is freed, yet variables and files are still there on the next resume;
 *   <li><b>delete</b> when the session stays quiet for long, so abandoned sandboxes do not pile up;
 *   <li><b>revert</b> then resume if the actor ever crashes.
 * </ol>
 *
 * <p>The actor name derives from the session id, so after an agent restart the session picks its
 * sandbox up again where it was.
 */
@ApplicationScoped
public class SandboxManager {

    private static final Logger LOG = Logger.getLogger(SandboxManager.class);

    @Inject
    SubstrateConfig config;

    @Inject
    AteApi api;

    @Inject
    SandboxClient client;

    private final ConcurrentMap<String, Sandbox> sandboxes = new ConcurrentHashMap<>();

    private volatile boolean templateChecked;

    /** One sandbox. The lock serializes lifecycle changes and runs, and the reaper skips a locked one. */
    private static final class Sandbox {
        final String actorName;
        final ReentrantLock lock = new ReentrantLock();
        volatile Instant lastUsed = Instant.now();
        volatile boolean suspended;
        ActorProxy proxy;

        Sandbox(String actorName) {
            this.actorName = actorName;
        }
    }

    /** What the REST API shows for a sandbox. */
    public record SandboxView(String actor, String state, String template, long version, long idleSeconds) {}

    // ------------------------------------------------------------------ lifecycle

    void onStart(@Observes StartupEvent event) {
        try {
            for (ActorInfo actor : api.listActors()) {
                if (actor.name().startsWith(config.sandbox().namePrefix() + "-")) {
                    sandboxes.computeIfAbsent(actor.name(), n -> {
                        Sandbox sb = new Sandbox(n);
                        sb.suspended = actor.state() == State.SUSPENDED;
                        return sb;
                    });
                }
            }
            LOG.infof("adopted %d existing sandbox(es) in atespace %s", sandboxes.size(), config.atespace());
        } catch (RuntimeException e) {
            // Start anyway, so the problem shows up as a clear error on first use.
            LOG.warnf("could not list sandboxes at startup: %s", e.getMessage());
        }
    }

    void onStop(@Observes ShutdownEvent event) {
        for (Sandbox sb : sandboxes.values()) {
            sb.lock.lock();
            try {
                closeProxy(sb);
                if (config.sandbox().suspendOnShutdown() && !sb.suspended) {
                    LOG.infof("suspending %s before shutdown", sb.actorName);
                    suspend(sb);
                }
            } catch (RuntimeException e) {
                LOG.warnf("could not suspend %s on shutdown: %s", sb.actorName, e.getMessage());
            } finally {
                sb.lock.unlock();
            }
        }
    }

    /** Suspends sandboxes that went quiet and deletes ones that were abandoned. */
    @Scheduled(every = "${substrate.sandbox.reap-interval}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void reap() {
        SubstrateConfig.Sandbox cfg = config.sandbox();
        for (Sandbox sb : sandboxes.values()) {
            if (!sb.lock.tryLock()) {
                continue; // in use right now
            }
            try {
                Duration idle = Duration.between(sb.lastUsed, Instant.now());
                if (idle.compareTo(cfg.idleDelete()) >= 0) {
                    LOG.infof("deleting %s, idle for %ds", sb.actorName, idle.toSeconds());
                    delete(sb);
                } else if (!sb.suspended && idle.compareTo(cfg.idleSuspend()) >= 0) {
                    LOG.infof("suspending %s, idle for %ds", sb.actorName, idle.toSeconds());
                    suspend(sb);
                }
            } catch (RuntimeException e) {
                LOG.warnf("reaper could not manage %s: %s", sb.actorName, e.getMessage());
            } finally {
                sb.lock.unlock();
            }
        }
    }

    // ------------------------------------------------------------------ operations

    /** Runs code in the session's sandbox, creating and resuming it as needed. */
    public ExecResult exec(String sessionId, String language, String code, Integer timeoutSeconds) {
        int timeout = timeoutSeconds != null ? timeoutSeconds : config.sandbox().execTimeoutSeconds();
        Sandbox sb = sandboxFor(sessionId);
        sb.lock.lock();
        try {
            ensureRunning(sb);
            ExecResult result;
            try {
                result = client.exec(sb.proxy.baseUri(), language, code, timeout);
            } catch (HttpTimeoutException e) {
                // The sandbox's own timeout is shorter, so this means it is stuck, not slow.
                throw recover(sb, e);
            } catch (ConnectException e) {
                // Nothing was sent, so reconnecting and sending again cannot run the code twice.
                LOG.warnf("%s: could not connect (%s); reconnecting once", sb.actorName, e.getMessage());
                closeProxy(sb);
                ensureRunning(sb);
                result = client.exec(sb.proxy.baseUri(), language, code, timeout);
            } catch (IOException e) {
                // The router answered 5xx or the connection dropped mid-run: the process died.
                throw recover(sb, e);
            }
            if (config.sandbox().checkpointEveryRun()) {
                checkpoint(sb);
            }
            return result;
        } catch (IOException e) {
            throw new AteApiException("Could not run code in sandbox " + sb.actorName + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AteApiException("Interrupted while running code in " + sb.actorName, e);
        } finally {
            sb.lastUsed = Instant.now();
            sb.lock.unlock();
        }
    }

    /**
     * The sandbox did not answer. Substrate does not mark an actor CRASHED when only the process
     * inside it dies, so it can sit RUNNING with nothing listening. Revert takes it back to its
     * last snapshot (it accepts a RUNNING actor), then it is resumed. The code is not retried: if
     * it killed the process once, it would again.
     */
    private SandboxCrashedException recover(Sandbox sb, IOException cause) {
        LOG.warnf("sandbox %s stopped answering (%s); reverting to its last snapshot", sb.actorName,
                cause.getMessage());
        closeProxy(sb);
        try {
            try {
                api.revert(sb.actorName);
            } catch (AteApiException e) {
                // No snapshot to go back to. Start over from the template.
                LOG.warnf("sandbox %s could not be reverted (%s); recreating it", sb.actorName, e.getMessage());
                api.delete(sb.actorName);
            }
            ensureRunning(sb);
        } catch (RuntimeException e) {
            throw new SandboxCrashedException("The sandbox stopped responding while running this code and could"
                    + " not be recovered: " + e.getMessage(), e);
        }
        return new SandboxCrashedException("The sandbox stopped responding while running this code, so it was"
                + " restored to its last snapshot. Variables and files created since then are gone. The code"
                + " may have crashed it, for example by exiting the interpreter or running out of memory.", cause);
    }

    /** Snapshot now, so a later crash reverts to this point. Caller holds the lock. */
    private void checkpoint(Sandbox sb) {
        long started = System.nanoTime();
        api.suspend(sb.actorName, true);
        api.resume(sb.actorName);
        LOG.debugf("checkpointed %s in %d ms", sb.actorName, (System.nanoTime() - started) / 1_000_000);
    }

    /** The sandbox server's own view of itself: pid, uptime, counters and variables. */
    public JsonNode serverStatus(String sessionId) {
        Sandbox sb = sandboxFor(sessionId);
        sb.lock.lock();
        try {
            ensureRunning(sb);
            return client.status(sb.proxy.baseUri());
        } catch (IOException e) {
            throw new AteApiException("Could not read status of " + sb.actorName + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AteApiException("Interrupted", e);
        } finally {
            sb.lastUsed = Instant.now();
            sb.lock.unlock();
        }
    }

    public SandboxView suspend(String sessionId) {
        Sandbox sb = sandboxFor(sessionId);
        sb.lock.lock();
        try {
            if (api.getActor(sb.actorName) == null) {
                throw new AteApiException("Session " + sessionId + " has no sandbox yet");
            }
            suspend(sb);
            return view(sb.actorName, api.getActor(sb.actorName));
        } finally {
            sb.lock.unlock();
        }
    }

    public SandboxView resume(String sessionId) {
        Sandbox sb = sandboxFor(sessionId);
        sb.lock.lock();
        try {
            ensureRunning(sb);
            sb.lastUsed = Instant.now();
            return view(sb.actorName, api.getActor(sb.actorName));
        } finally {
            sb.lock.unlock();
        }
    }

    /** Deletes the session's sandbox and its snapshot. */
    public void destroy(String sessionId) {
        Sandbox sb = sandboxFor(sessionId);
        sb.lock.lock();
        try {
            delete(sb);
        } finally {
            sb.lock.unlock();
        }
    }

    /** The session's sandbox as Substrate sees it, or null if it has none. Does not create one. */
    public SandboxView describe(String sessionId) {
        String name = SandboxNames.actorName(config.sandbox().namePrefix(), sessionId);
        ActorInfo actor = api.getActor(name);
        return actor == null ? null : view(name, actor);
    }

    /** Every sandbox in the atespace, straight from ate-api. */
    public List<SandboxView> list() {
        String prefix = config.sandbox().namePrefix() + "-";
        return api.listActors().stream()
                .filter(a -> a.name().startsWith(prefix))
                .map(a -> view(a.name(), a))
                .toList();
    }

    // -------------------------------------------------------------------- internals

    private Sandbox sandboxFor(String sessionId) {
        String name = SandboxNames.actorName(config.sandbox().namePrefix(), sessionId);
        return sandboxes.computeIfAbsent(name, Sandbox::new);
    }

    private SandboxView view(String name, ActorInfo actor) {
        Sandbox sb = sandboxes.get(name);
        long idle = sb == null ? 0 : Duration.between(sb.lastUsed, Instant.now()).toSeconds();
        return new SandboxView(
                name,
                actor == null ? "NOT_CREATED" : actor.state().name(),
                actor == null ? "" : actor.template(),
                actor == null ? 0 : actor.version(),
                idle);
    }

    /** Brings the actor to RUNNING, creating it first if needed, and makes sure a proxy reaches it. Caller holds the lock. */
    private void ensureRunning(Sandbox sb) {
        awaitTemplate();
        long started = System.nanoTime();
        String action = "already running";

        ActorInfo actor = api.getActor(sb.actorName);
        if (actor == null) {
            actor = api.createActor(sb.actorName, config.template());
            LOG.infof("created sandbox %s from template %s", sb.actorName, config.template());
            action = "created and resumed";
        }

        Instant deadline = Instant.now().plus(config.sandbox().readyTimeout());
        while (actor.state() != State.RUNNING) {
            if (Instant.now().isAfter(deadline)) {
                throw new AteApiException("Sandbox " + sb.actorName + " is still " + actor.state() + " after "
                        + config.sandbox().readyTimeout());
            }
            switch (actor.state()) {
                case SUSPENDED -> {
                    actor = api.resume(sb.actorName);
                    if (action.equals("already running")) {
                        action = "resumed";
                    }
                }
                case CRASHED -> {
                    LOG.warnf("sandbox %s crashed (%s); reverting to its last snapshot", sb.actorName,
                            actor.crashMessage());
                    actor = api.revert(sb.actorName);
                    action = "reverted and resumed";
                }
                case RESUMING, SUSPENDING, REVERTING -> {
                    sleep(500);
                    actor = refetch(sb);
                }
                case DELETING -> throw new AteApiException("Sandbox " + sb.actorName + " is being deleted");
                default -> throw new AteApiException("Sandbox " + sb.actorName + " is in state " + actor.state());
            }
        }
        sb.suspended = false;
        if (!action.equals("already running")) {
            LOG.infof("sandbox %s %s in %d ms", sb.actorName, action, (System.nanoTime() - started) / 1_000_000);
        }
        ensureProxy(sb);
    }

    private ActorInfo refetch(Sandbox sb) {
        ActorInfo actor = api.getActor(sb.actorName);
        if (actor == null) {
            throw new AteApiException("Sandbox " + sb.actorName + " disappeared");
        }
        return actor;
    }

    private void ensureProxy(Sandbox sb) {
        if (sb.proxy != null && sb.proxy.isAlive()) {
            return;
        }
        closeProxy(sb);
        long started = System.nanoTime();
        try {
            sb.proxy = ActorProxy.start(config, sb.actorName);
        } catch (IOException e) {
            throw new AteApiException("Could not open a route to sandbox " + sb.actorName + ": " + e.getMessage(), e);
        }
        LOG.infof("route to %s ready on %s in %d ms", sb.actorName, sb.proxy.baseUri(),
                (System.nanoTime() - started) / 1_000_000);
    }

    private void suspend(Sandbox sb) {
        ActorInfo actor = api.getActor(sb.actorName);
        if (actor != null && actor.state() == State.RUNNING) {
            long started = System.nanoTime();
            // Durable: wait until the snapshot is in object storage, so a node failure cannot lose it.
            api.suspend(sb.actorName, true);
            LOG.infof("sandbox %s suspended in %d ms", sb.actorName, (System.nanoTime() - started) / 1_000_000);
        }
        sb.suspended = true;
    }

    private void delete(Sandbox sb) {
        closeProxy(sb);
        api.delete(sb.actorName);
        sandboxes.remove(sb.actorName);
        LOG.infof("deleted sandbox %s", sb.actorName);
    }

    private void closeProxy(Sandbox sb) {
        if (sb.proxy != null) {
            sb.proxy.close();
            sb.proxy = null;
        }
    }

    /** Waits for the template's golden snapshot once. Until then new actors would cold-boot. */
    private void awaitTemplate() {
        if (templateChecked) {
            return;
        }
        Instant deadline = Instant.now().plus(config.sandbox().readyTimeout());
        while (true) {
            TemplateInfo info = api.template(config.template());
            switch (info.state()) {
                case READY -> {
                    templateChecked = true;
                    return;
                }
                case MISSING -> throw new AteApiException(info.detail()
                        + ". Create it first: see scripts/setup.sh and manifests/actor-template.yaml.");
                case FAILED -> throw new AteApiException("Template " + config.template()
                        + " failed to build its golden snapshot: " + info.detail());
                case BUILDING -> {
                    if (Instant.now().isAfter(deadline)) {
                        throw new AteApiException("Template " + config.template() + " is not ready after "
                                + config.sandbox().readyTimeout());
                    }
                    sleep(1000);
                }
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AteApiException("Interrupted");
        }
    }
}
