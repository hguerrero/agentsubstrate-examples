package com.example.sandboxagent.substrate;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

/** Everything the agent needs to know about the Substrate cluster. See application.properties. */
@ConfigMapping(prefix = "substrate")
public interface SubstrateConfig {

    Api api();

    DataPlane dataPlane();

    Sandbox sandbox();

    /** The atespace the agent's actors live in. The agent's role is limited to it. */
    @WithDefault("java-agent")
    String atespace();

    /** The ActorTemplate every sandbox is created from. It must already exist. */
    @WithDefault("python-sandbox")
    String template();

    interface Api {
        /** host:port of ate-api-server, normally a kubectl port-forward to svc/api. */
        @WithDefault("localhost:8443")
        String target();

        /**
         * TLS server name. The serving certificate only names in-cluster Service names, so
         * this stays api.ate-system.svc whatever address {@link #target()} dials.
         */
        @WithDefault("api.ate-system.svc")
        String authority();

        /** PEM file with the servicedns.podcert.ate.dev/identity trust bundle. */
        Optional<Path> caFile();

        /** File holding a bearer token for ate-api. Read again on every call, so you can refresh it. */
        Optional<Path> tokenFile();
    }

    /** How the agent reaches the HTTP server inside a running actor. */
    interface DataPlane {
        /** The kubectl binary used to run {@code kubectl ate proxy actor}. */
        @WithDefault("kubectl")
        String kubectl();

        Optional<String> context();

        Optional<String> kubeconfig();

        /** Port the sandbox server listens on inside the actor. */
        @WithDefault("8080")
        int actorPort();

        @WithDefault("PT45S")
        Duration proxyStartTimeout();
    }

    interface Sandbox {
        /** Prefix of every actor name this agent creates. Used to find its own actors. */
        @WithDefault("sbx")
        String namePrefix();

        /** Suspend a sandbox that has not been used for this long. This frees its worker. */
        @WithDefault("PT60S")
        Duration idleSuspend();

        /** Delete a sandbox that has not been used for this long. */
        @WithDefault("PT30M")
        Duration idleDelete();

        /** How long to wait for a new template's golden snapshot and for state changes. */
        @WithDefault("PT2M")
        Duration readyTimeout();

        /** How often the agent looks for idle sandboxes to suspend or delete. */
        @WithDefault("PT15S")
        Duration reapInterval();

        /**
         * Snapshot the sandbox after every successful run (a suspend and a resume, about a quarter
         * of a second). If the sandbox crashes, it then comes back as it was after the last
         * successful run, not as it was at its last idle suspend.
         */
        @WithDefault("false")
        boolean checkpointEveryRun();

        /** Suspend running sandboxes when the agent stops, so no state is lost. */
        @WithDefault("true")
        boolean suspendOnShutdown();

        @WithDefault("30")
        int execTimeoutSeconds();
    }
}
