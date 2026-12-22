package com.example.sandboxagent.sandbox;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Maps a chat session id to an actor name.
 *
 * <p>Actor names must be DNS-1123 labels: lower case letters, digits and '-', at most 63
 * characters. The mapping is deterministic, so an agent that restarts finds the sandbox a session
 * already had. A short hash of the original id keeps two ids that clean up to the same text apart.
 */
public final class SandboxNames {

    private static final int MAX_LENGTH = 63;
    private static final int HASH_CHARS = 8;

    private SandboxNames() {}

    public static String actorName(String prefix, String sessionId) {
        String slug = sessionId.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        String suffix = "-" + hash(sessionId);
        int room = MAX_LENGTH - prefix.length() - 1 - suffix.length();
        if (slug.length() > room) {
            slug = slug.substring(0, room).replaceAll("-+$", "");
        }
        return slug.isEmpty() ? prefix + suffix : prefix + "-" + slug + suffix;
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, HASH_CHARS);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
