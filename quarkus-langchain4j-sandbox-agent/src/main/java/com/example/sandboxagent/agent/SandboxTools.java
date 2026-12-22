package com.example.sandboxagent.agent;

import com.example.sandboxagent.sandbox.ExecResult;
import com.example.sandboxagent.sandbox.SandboxManager;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.jboss.logging.Logger;

/**
 * The tools the model can call. Each one runs code in the calling session's sandbox: a Substrate
 * actor. The model never touches ate-api; it only sees "run this" and gets output back.
 *
 * <p>{@code @ToolMemoryId} is the chat session id, the same one the AI service uses for memory.
 * LangChain4j fills it in, and the model cannot see or change it, so one session can never reach
 * another session's sandbox.
 */
@ApplicationScoped
public class SandboxTools {

    private static final Logger LOG = Logger.getLogger(SandboxTools.class);

    /** What one tool result may add to the model's context. */
    private static final int MAX_CHARS = 8_000;

    @Inject
    SandboxManager sandboxes;

    @Tool("Run Python code in your sandbox and return its output. The interpreter keeps its state "
            + "between calls, like a notebook: variables, imports and functions you define stay available. "
            + "Use print() to see values. pandas and numpy are installed. There is no internet access.")
    public String runPython(@ToolMemoryId String sessionId, @P("Python source code to run") String code) {
        return run(sessionId, "python", code);
    }

    @Tool("Run a shell command (sh -c) in the sandbox's /workspace directory and return its output. "
            + "Each command is a fresh process, so cd and shell variables do not carry over, but files do. "
            + "There is no internet access.")
    public String runShell(@ToolMemoryId String sessionId, @P("The shell command") String command) {
        return run(sessionId, "shell", command);
    }

    @Tool("Write a text file in the sandbox. A relative path is inside /workspace. Files persist "
            + "between calls. Overwrites the file if it exists.")
    public String writeFile(
            @ToolMemoryId String sessionId,
            @P("File path, for example data.csv or src/main.py") String path,
            @P("The complete file content") String content) {
        // Send the content base64-encoded so no quoting in it can change the program that writes it.
        String encoded = Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
        String program = """
                import base64, os
                path = %s
                os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
                with open(path, "wb") as f:
                    f.write(base64.b64decode("%s"))
                print("wrote", os.path.abspath(path))
                """.formatted(pythonString(path), encoded);
        return run(sessionId, "python", program);
    }

    @Tool("Read a text file from the sandbox. A relative path is inside /workspace.")
    public String readFile(@ToolMemoryId String sessionId, @P("File path") String path) {
        return run(sessionId, "python", "print(open(%s).read())".formatted(pythonString(path)));
    }

    private String run(String sessionId, String language, String code) {
        LOG.infof("[%s] tool %s:%n%s", sessionId, language, code);
        try {
            ExecResult result = sandboxes.exec(sessionId, language, code, null);
            LOG.infof("[%s] exit=%d in %d ms", sessionId, result.exitCode(), result.durationMs());
            return result.forModel(MAX_CHARS);
        } catch (RuntimeException e) {
            // Give the model the failure as text. It can explain it or try something else.
            LOG.warnf("[%s] sandbox error: %s", sessionId, e.getMessage());
            return "The sandbox failed to run this: " + e.getMessage();
        }
    }

    /** A Python string literal for the value, with every special character escaped. */
    static String pythonString(String value) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\x%02x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
