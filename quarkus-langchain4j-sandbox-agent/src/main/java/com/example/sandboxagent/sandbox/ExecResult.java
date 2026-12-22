package com.example.sandboxagent.sandbox;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** What the sandbox server returns for one /exec call. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ExecResult(String stdout, String stderr, int exitCode, long durationMs) {

    /** Renders the result the way a model reads it best, clipped so one noisy run cannot fill its context. */
    public String forModel(int maxChars) {
        StringBuilder sb = new StringBuilder();
        sb.append("exit_code: ").append(exitCode).append('\n');
        if (!stdout.isEmpty()) {
            sb.append("stdout:\n").append(clip(stdout, maxChars)).append('\n');
        }
        if (!stderr.isEmpty()) {
            sb.append("stderr:\n").append(clip(stderr, maxChars)).append('\n');
        }
        if (stdout.isEmpty() && stderr.isEmpty()) {
            sb.append("(no output)\n");
        }
        return sb.toString();
    }

    private static String clip(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "\n... [" + (text.length() - max) + " more characters not shown]";
    }
}
