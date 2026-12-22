package com.example.sandboxagent.sandbox;

import com.example.sandboxagent.substrate.AteApiException;

/**
 * The sandbox stopped answering while it ran some code. Substrate still showed the actor as
 * RUNNING, so it was reverted to its last snapshot and resumed. The message tells the model what
 * happened and what was lost, so it can carry on instead of retrying blindly.
 */
public class SandboxCrashedException extends AteApiException {

    public SandboxCrashedException(String message, Throwable cause) {
        super(message, cause);
    }
}
