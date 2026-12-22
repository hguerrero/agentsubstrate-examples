package com.example.sandboxagent.sandbox;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ExecResultTest {

    @Test
    void showsOutputAndExitCode() {
        String text = new ExecResult("42\n", "", 0, 5).forModel(100);
        assertTrue(text.startsWith("exit_code: 0"));
        assertTrue(text.contains("stdout:\n42"));
        assertFalse(text.contains("stderr"));
    }

    @Test
    void saysSoWhenThereIsNoOutput() {
        assertTrue(new ExecResult("", "", 0, 1).forModel(100).contains("(no output)"));
    }

    @Test
    void clipsLongOutputSoOneRunCannotFillTheModelContext() {
        String text = new ExecResult("x".repeat(1000), "", 0, 1).forModel(100);
        assertTrue(text.contains("900 more characters not shown"));
        assertTrue(text.length() < 300);
    }
}
