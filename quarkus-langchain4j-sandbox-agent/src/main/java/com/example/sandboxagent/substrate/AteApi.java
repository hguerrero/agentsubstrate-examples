package com.example.sandboxagent.substrate;

import com.example.sandboxagent.substrate.ActorInfo.TemplateInfo;
import com.example.sandboxagent.substrate.ActorInfo.TemplateState;
import io.grpc.CallCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslProvider;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import substrate.ateapi.v1.Ateapi;
import substrate.ateapi.v1.ControlGrpc;

/**
 * A thin, typed facade over the Agent Substrate control plane ({@code substrate.ateapi.v1.Control}).
 *
 * <p>Only the calls a sandbox orchestrator needs are here: read a template, and create, get, list,
 * resume, suspend, revert and delete actors. Every call goes through one TLS channel to
 * ate-api-server and carries a bearer token.
 */
@ApplicationScoped
public class AteApi {

    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    /** Resume and suspend restore or capture a whole sandbox, so they get more time than a lookup. */
    private static final long QUICK_SECONDS = 20;

    private static final long LIFECYCLE_SECONDS = 120;

    @Inject
    SubstrateConfig config;

    private ManagedChannel channel;
    private ControlGrpc.ControlBlockingStub stub;

    private synchronized ControlGrpc.ControlBlockingStub stub() {
        if (stub == null) {
            SubstrateConfig.Api api = config.api();
            try {
                NettyChannelBuilder builder =
                        NettyChannelBuilder.forTarget(api.target()).overrideAuthority(api.authority());
                // Use the JDK's TLS, not the BoringSSL that grpc-netty-shaded picks by default.
                // Substrate's certificates are signed with Ed25519. With BoringSSL, grpc hands the
                // certificate check to the JDK trust manager without a JDK handshake session, and
                // the JDK's algorithm constraints then reject Ed25519 ("Algorithm constraints check
                // failed on signature algorithm: Ed25519"). With the JDK provider it just works.
                SslContextBuilder ssl = GrpcSslContexts.configure(SslContextBuilder.forClient(), SslProvider.JDK);
                // Without a CA file we fall back to the JVM trust store, which will not trust
                // Substrate's private CA. The error then tells you to set the file.
                if (api.caFile().isPresent()) {
                    ssl.trustManager(api.caFile().get().toFile());
                }
                channel = builder.sslContext(ssl.build()).build();
            } catch (IOException e) {
                throw new AteApiException("Cannot read substrate.api.ca-file: " + e.getMessage(), e);
            }
            CallCredentials credentials = new FileTokenCredentials(api.tokenFile().orElse(null));
            stub = ControlGrpc.newBlockingStub(channel).withCallCredentials(credentials);
        }
        return stub;
    }

    @PreDestroy
    synchronized void close() {
        if (channel != null) {
            channel.shutdown();
        }
    }

    // ------------------------------------------------------------------ templates

    /** Reads the template and reports whether its golden snapshot is built. */
    public TemplateInfo template(String name) {
        try {
            Ateapi.ActorTemplate t = call(QUICK_SECONDS, s -> s.getActorTemplate(
                            Ateapi.GetActorTemplateRequest.newBuilder()
                                    .setActorTemplate(ref(name))
                                    .build()));
            Ateapi.GoldenSnapshotStatus golden = t.getStatus().getGoldenSnapshotStatus();
            if (!golden.getErrorMessage().isEmpty()) {
                return new TemplateInfo(TemplateState.FAILED, golden.getErrorMessage());
            }
            if (golden.hasGoldenTag() && !golden.getGoldenTag().getName().isEmpty()) {
                return new TemplateInfo(TemplateState.READY, golden.getGoldenTag().getName());
            }
            return new TemplateInfo(TemplateState.BUILDING, "golden snapshot not built yet");
        } catch (NotFound e) {
            return new TemplateInfo(TemplateState.MISSING, "template " + qualified(name) + " not found");
        }
    }

    // --------------------------------------------------------------------- actors

    /** Returns the actor, or null if it does not exist. */
    public ActorInfo getActor(String name) {
        try {
            return toInfo(call(QUICK_SECONDS, s -> s.getActor(
                            Ateapi.GetActorRequest.newBuilder().setActor(ref(name)).build())));
        } catch (NotFound e) {
            return null;
        }
    }

    /**
     * Creates an actor from the template. It starts SUSPENDED, seeded from the template's golden
     * snapshot, so it holds no worker until {@link #resume}.
     */
    public ActorInfo createActor(String name, String template) {
        Ateapi.Actor actor = Ateapi.Actor.newBuilder()
                .setMetadata(Ateapi.ResourceMetadata.newBuilder()
                        .setAtespace(config.atespace())
                        .setName(name))
                .setActorTemplate(ref(template))
                .build();
        return toInfo(call(QUICK_SECONDS, s -> s.createActor(
                        Ateapi.CreateActorRequest.newBuilder().setActor(actor).build())));
    }

    /** Restores the actor from its snapshot onto a free worker. Returns once its wakeup probe passes. */
    public ActorInfo resume(String name) {
        return toInfo(call(LIFECYCLE_SECONDS, s -> s.resumeActor(
                        Ateapi.ResumeActorRequest.newBuilder().setActor(ref(name)).build()))
                .getActor());
    }

    /**
     * Snapshots the actor's memory and disk and frees its worker.
     *
     * @param durable wait until the snapshot is in object storage, not just on the node. Use it
     *     when you cannot afford to lose the state if the node goes away.
     */
    public ActorInfo suspend(String name, boolean durable) {
        Ateapi.SuspendActorRequest request = Ateapi.SuspendActorRequest.newBuilder()
                .setActor(ref(name))
                .setOptions(Ateapi.SuspendOptions.newBuilder()
                        .setMode(durable
                                ? Ateapi.DurabilityMode.DURABILITY_MODE_SYNCHRONOUS
                                : Ateapi.DurabilityMode.DURABILITY_MODE_ASYNCHRONOUS))
                .build();
        return toInfo(call(LIFECYCLE_SECONDS, s -> s.suspendActor(request)).getActor());
    }

    /** Takes a CRASHED actor back to SUSPENDED at its last snapshot. */
    public ActorInfo revert(String name) {
        return toInfo(call(LIFECYCLE_SECONDS, s -> s.revertActor(
                        Ateapi.RevertActorRequest.newBuilder().setActor(ref(name)).build()))
                .getActor());
    }

    /** Deletes the actor and the snapshot it owns. Deleting an actor that is gone is not an error. */
    public void delete(String name) {
        try {
            call(LIFECYCLE_SECONDS, s -> s.deleteActor(
                            Ateapi.DeleteActorRequest.newBuilder().setActor(ref(name)).build()));
        } catch (NotFound e) {
            // already gone
        }
    }

    /** Lists the actors in the agent's atespace, following pagination. */
    public List<ActorInfo> listActors() {
        List<ActorInfo> actors = new ArrayList<>();
        String pageToken = "";
        do {
            String token = pageToken;
            Ateapi.ListActorsResponse page = call(QUICK_SECONDS, s -> s.listActors(
                            Ateapi.ListActorsRequest.newBuilder()
                                    .setAtespace(config.atespace())
                                    .setOptions(Ateapi.ListOptions.newBuilder()
                                            .setPageSize(100)
                                            .setPageToken(token))
                                    .build()));
            page.getActorsList().forEach(a -> actors.add(toInfo(a)));
            pageToken = page.getNextPageToken();
        } while (!pageToken.isEmpty());
        return actors;
    }

    // -------------------------------------------------------------------- helpers

    private Ateapi.ObjectRef ref(String name) {
        return Ateapi.ObjectRef.newBuilder().setAtespace(config.atespace()).setName(name).build();
    }

    private String qualified(String name) {
        return config.atespace() + "/" + name;
    }

    private ActorInfo toInfo(Ateapi.Actor a) {
        Ateapi.ActorStatus status = a.getStatus();
        return new ActorInfo(
                a.getMetadata().getName(),
                switch (status.getState()) {
                    case ACTOR_STATE_RESUMING -> ActorInfo.State.RESUMING;
                    case ACTOR_STATE_RUNNING -> ActorInfo.State.RUNNING;
                    case ACTOR_STATE_SUSPENDING -> ActorInfo.State.SUSPENDING;
                    case ACTOR_STATE_SUSPENDED -> ActorInfo.State.SUSPENDED;
                    case ACTOR_STATE_CRASHED -> ActorInfo.State.CRASHED;
                    case ACTOR_STATE_DELETING -> ActorInfo.State.DELETING;
                    case ACTOR_STATE_REVERTING -> ActorInfo.State.REVERTING;
                    default -> ActorInfo.State.UNKNOWN;
                },
                a.getActorTemplate().getName(),
                a.getMetadata().getVersion(),
                status.getCrash().getMessage());
    }

    private interface Rpc<T> {
        T run(ControlGrpc.ControlBlockingStub stub);
    }

    private static final class NotFound extends RuntimeException {
        NotFound() {
            super(null, null, false, false);
        }
    }

    private <T> T call(long deadlineSeconds, Rpc<T> rpc) {
        try {
            return rpc.run(stub().withDeadlineAfter(deadlineSeconds, TimeUnit.SECONDS));
        } catch (StatusRuntimeException e) {
            throw translate(e);
        }
    }

    private RuntimeException translate(StatusRuntimeException e) {
        Status status = e.getStatus();
        String target = config.api().target();
        return switch (status.getCode()) {
            case NOT_FOUND -> new NotFound();
            case UNAVAILABLE -> new AteApiException(
                    "Cannot reach ate-api at " + target + " (" + status.getDescription() + "; " + rootCause(e)
                            + "). Is the port-forward running (scripts/port-forward.sh)? Is substrate.api.ca-file"
                            + " the cluster's trust bundle (scripts/credentials.sh)?", e);
            case UNAUTHENTICATED -> new AteApiException(
                    "ate-api rejected the credentials (" + status.getDescription() + "). The token may have"
                            + " expired: rerun scripts/credentials.sh.", e);
            case PERMISSION_DENIED -> new AteApiException(
                    "ate-api denied the call: " + status.getDescription(), e);
            case DEADLINE_EXCEEDED -> new AteApiException("ate-api call timed out", e);
            default -> new AteApiException(
                    "ate-api call failed: " + status.getCode() + " " + status.getDescription(), e);
        };
    }

    private static String rootCause(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    /** Sends the contents of a token file as a bearer token, reading it again on every call. */
    private static final class FileTokenCredentials extends CallCredentials {
        private final Path tokenFile;

        FileTokenCredentials(Path tokenFile) {
            this.tokenFile = tokenFile;
        }

        @Override
        public void applyRequestMetadata(RequestInfo requestInfo, Executor executor, MetadataApplier applier) {
            executor.execute(() -> {
                if (tokenFile == null) {
                    applier.fail(Status.UNAUTHENTICATED.withDescription("substrate.api.token-file is not set"));
                    return;
                }
                try {
                    Metadata headers = new Metadata();
                    headers.put(AUTHORIZATION, "Bearer " + Files.readString(tokenFile).trim());
                    applier.apply(headers);
                } catch (IOException e) {
                    applier.fail(Status.UNAUTHENTICATED
                            .withDescription("cannot read token file " + tokenFile)
                            .withCause(e));
                }
            });
        }
    }
}
