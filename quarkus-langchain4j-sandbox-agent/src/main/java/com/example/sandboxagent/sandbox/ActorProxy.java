package com.example.sandboxagent.sandbox;

import com.example.sandboxagent.substrate.SubstrateConfig;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * A local port that leads to one actor, through the Substrate router.
 *
 * <p>ate-api only manages actors. To send traffic to the process inside one, a client has to
 * come through {@code atenet-router}, and the router admits only clients that hold an allowed
 * SPIFFE certificate. {@code kubectl ate proxy actor} gets that certificate from the cluster and
 * forwards a local port to the actor. If the actor is suspended when a request arrives, the router
 * resumes it first.
 *
 * <p>This class starts that command and reads the port it picked. The proxy needs a kubeconfig
 * that may create PodCertificateRequests in ate-system, so this suits a developer laptop. For a
 * service in production, put a reverse proxy that authenticates to the router in front of the
 * actors instead.
 */
final class ActorProxy implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ActorProxy.class);

    /** The line kubectl-ate prints once the listener is open: "Proxying 127.0.0.1:54808 -> ns/actor:8080". */
    private static final Pattern LISTENING = Pattern.compile("Proxying 127\\.0\\.0\\.1:(\\d+) ->");

    private final Process process;
    private final int port;

    private ActorProxy(Process process, int port) {
        this.process = process;
        this.port = port;
    }

    static ActorProxy start(SubstrateConfig config, String actorName) throws IOException {
        SubstrateConfig.DataPlane dp = config.dataPlane();
        List<String> command = command(
                dp.kubectl(), dp.context().orElse(null), dp.kubeconfig().orElse(null), config.atespace(),
                actorName, dp.actorPort());
        LOG.debugf("starting %s", String.join(" ", command));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();

        CompletableFuture<Integer> listening = new CompletableFuture<>();
        List<String> output = new ArrayList<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader in =
                    new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    Integer found = parsePort(line);
                    if (found != null && !listening.isDone()) {
                        listening.complete(found);
                    } else if (!listening.isDone()) {
                        output.add(line);
                    } else {
                        LOG.debugf("[proxy %s] %s", actorName, line);
                    }
                }
            } catch (IOException e) {
                // the process was closed
            }
            listening.completeExceptionally(
                    new IOException("kubectl ate proxy exited: " + String.join(" | ", output)));
        }, "actor-proxy-" + actorName);
        reader.setDaemon(true);
        reader.start();

        try {
            int port = listening.get(config.dataPlane().proxyStartTimeout().toMillis(), TimeUnit.MILLISECONDS);
            return new ActorProxy(process, port);
        } catch (TimeoutException e) {
            process.destroyForcibly();
            throw new IOException("kubectl ate proxy did not start within "
                    + config.dataPlane().proxyStartTimeout() + ": " + String.join(" | ", output), e);
        } catch (ExecutionException e) {
            process.destroyForcibly();
            throw new IOException(e.getCause().getMessage()
                    + ". Is the kubectl-ate plugin installed, and does your kubeconfig reach the cluster?", e.getCause());
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while starting kubectl ate proxy", e);
        }
    }

    /** The command line. Local port 0 asks kubectl-ate to pick a free one. */
    static List<String> command(
            String kubectl, String context, String kubeconfig, String atespace, String actorName, int actorPort) {
        List<String> command = new ArrayList<>();
        command.add(kubectl);
        command.add("ate");
        // Global flags go after the plugin name: kubectl rejects flags placed before it.
        if (context != null && !context.isBlank()) {
            command.add("--context");
            command.add(context);
        }
        if (kubeconfig != null && !kubeconfig.isBlank()) {
            command.add("--kubeconfig");
            command.add(kubeconfig);
        }
        command.add("proxy");
        command.add("actor");
        command.add(actorName);
        command.add("-a");
        command.add(atespace);
        command.add("0:" + actorPort);
        return command;
    }

    static Integer parsePort(String line) {
        Matcher m = LISTENING.matcher(line);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    boolean isAlive() {
        return process.isAlive();
    }

    URI baseUri() {
        return URI.create("http://127.0.0.1:" + port);
    }

    @Override
    public void close() {
        process.destroy();
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
