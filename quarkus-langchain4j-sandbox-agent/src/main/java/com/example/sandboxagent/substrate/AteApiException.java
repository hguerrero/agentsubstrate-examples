package com.example.sandboxagent.substrate;

/** An ate-api call failed. The message says what to do about it where we know. */
public class AteApiException extends RuntimeException {

    public AteApiException(String message, Throwable cause) {
        super(message, cause);
    }

    public AteApiException(String message) {
        super(message);
    }
}
