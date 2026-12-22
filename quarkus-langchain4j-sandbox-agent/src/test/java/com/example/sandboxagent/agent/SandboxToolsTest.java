package com.example.sandboxagent.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class SandboxToolsTest {

    @Test
    void writesAPythonStringLiteral() {
        assertEquals("\"a.txt\"", SandboxTools.pythonString("a.txt"));
        assertEquals("\"line1\\nline2\"", SandboxTools.pythonString("line1\nline2"));
        assertEquals("\"back\\\\slash\"", SandboxTools.pythonString("back\\slash"));
    }

    @Test
    void keepsAHostilePathInsideTheLiteral() {
        // The path comes from the model. It must never be able to end the string and run code.
        String hostile = "x\"); import os; os.system(\"id\"); (\"";
        assertEquals("\"x\\\"); import os; os.system(\\\"id\\\"); (\\\"\"", SandboxTools.pythonString(hostile));
    }
}
