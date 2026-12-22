package com.example.sandboxagent.substrate;

/** The few fields of a Substrate Actor that the agent cares about. */
public record ActorInfo(String name, State state, String template, long version, String crashMessage) {

    /** Mirrors substrate.ateapi.v1.ActorState. */
    public enum State {
        RESUMING,
        RUNNING,
        SUSPENDING,
        SUSPENDED,
        CRASHED,
        DELETING,
        REVERTING,
        UNKNOWN;

        /** A state that will change on its own: wait and look again. */
        public boolean isTransitional() {
            return this == RESUMING || this == SUSPENDING || this == REVERTING;
        }
    }

    /** Where a template's golden snapshot is. New actors only start fast once it is READY. */
    public enum TemplateState {
        MISSING,
        BUILDING,
        READY,
        FAILED
    }

    public record TemplateInfo(TemplateState state, String detail) {}
}
