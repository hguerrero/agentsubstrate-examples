package com.example.sandboxagent.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Talks HTTP to the sandbox server (sandbox-image/server.py) inside an actor. */
@ApplicationScoped
public class SandboxClient {

    /** Extra time on top of the code's own timeout, for the router to wake a suspended actor. */
    private static final int OVERHEAD_SECONDS = 30;

    @Inject
    ObjectMapper mapper;

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public ExecResult exec(URI base, String language, String code, int timeoutSeconds)
            throws IOException, InterruptedException {
        String body = mapper.writeValueAsString(
                Map.of("language", language, "code", code, "timeoutSeconds", timeoutSeconds));
        HttpRequest request = HttpRequest.newBuilder(base.resolve("/exec"))
                .timeout(Duration.ofSeconds(timeoutSeconds + OVERHEAD_SECONDS))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("sandbox returned HTTP " + response.statusCode() + ": " + response.body());
        }
        return mapper.readValue(response.body(), ExecResult.class);
    }

    /** The sandbox server's /status: its pid, uptime and run counters. */
    public JsonNode status(URI base) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(base.resolve("/status"))
                .timeout(Duration.ofSeconds(OVERHEAD_SECONDS))
                .GET()
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("sandbox returned HTTP " + response.statusCode() + ": " + response.body());
        }
        return mapper.readTree(response.body());
    }
}
