package com.example.sandboxagent.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class SandboxNamesTest {

    /** The actor name rule: a DNS-1123 label. */
    private static final Pattern DNS_LABEL = Pattern.compile("[a-z]([a-z0-9-]{0,61}[a-z0-9])?");

    @Test
    void producesValidActorNames() {
        for (String id : new String[] {"alice", "Alice", "a b c", "x_y.z", "日本語", "---", "", "UPPER-and-lower_123"}) {
            String name = SandboxNames.actorName("sbx", id);
            assertTrue(DNS_LABEL.matcher(name).matches(), "not a DNS label: '" + name + "' for id '" + id + "'");
        }
    }

    @Test
    void isDeterministicSoARestartFindsTheSameSandbox() {
        assertEquals(SandboxNames.actorName("sbx", "alice"), SandboxNames.actorName("sbx", "alice"));
    }

    @Test
    void keepsIdsApartThatCleanUpToTheSameText() {
        assertNotEquals(SandboxNames.actorName("sbx", "a.b"), SandboxNames.actorName("sbx", "a_b"));
        assertNotEquals(SandboxNames.actorName("sbx", "Alice"), SandboxNames.actorName("sbx", "alice"));
    }

    @Test
    void staysWithinTheLengthLimit() {
        String longId = "x".repeat(500);
        assertTrue(SandboxNames.actorName("sbx", longId).length() <= 63);
        // Two long ids that share a prefix must still differ.
        assertNotEquals(SandboxNames.actorName("sbx", longId + "1"), SandboxNames.actorName("sbx", longId + "2"));
    }

    @Test
    void startsWithThePrefixSoTheAgentCanFindItsOwnActors() {
        assertTrue(SandboxNames.actorName("sbx", "alice").startsWith("sbx-"));
        assertTrue(SandboxNames.actorName("sbx", "").startsWith("sbx-"));
    }
}
