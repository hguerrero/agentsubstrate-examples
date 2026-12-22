package com.example.sandboxagent.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;

class ActorProxyTest {

    @Test
    void readsThePortKubectlAtePicked() {
        assertEquals(54808, ActorProxy.parsePort("Proxying 127.0.0.1:54808 -> java-agent/sbx-test:8080"));
    }

    @Test
    void ignoresOtherOutput() {
        assertNull(ActorProxy.parsePort("Warning: no --token-file given"));
        assertNull(ActorProxy.parsePort("Failed to connect to java-agent/sbx-test:8080: boom"));
    }

    @Test
    void putsGlobalFlagsAfterThePluginName() {
        // kubectl rejects "kubectl --context x ate ...": flags must follow the plugin name.
        assertEquals(
                List.of("kubectl", "ate", "--context", "kind-x", "proxy", "actor", "sbx-a", "-a", "java-agent", "0:8080"),
                ActorProxy.command("kubectl", "kind-x", null, "java-agent", "sbx-a", 8080));
    }

    @Test
    void leavesOutFlagsThatAreNotSet() {
        assertEquals(
                List.of("kubectl", "ate", "proxy", "actor", "sbx-a", "-a", "java-agent", "0:9000"),
                ActorProxy.command("kubectl", "", null, "java-agent", "sbx-a", 9000));
    }
}
