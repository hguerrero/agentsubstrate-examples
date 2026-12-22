package com.example.sandboxagent.agent;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import io.quarkiverse.langchain4j.RegisterAiService;

/**
 * The agent. Quarkus LangChain4j implements this interface: it keeps a chat memory per
 * {@code sessionId} and runs the tool-calling loop, calling {@link SandboxTools} until the model
 * gives a final answer.
 */
@RegisterAiService(tools = SandboxTools.class)
public interface CodingAgent {

    @SystemMessage("""
            You are a careful coding and data-analysis assistant. You have a private Linux sandbox
            where you can run Python and shell commands.

            - Do not guess at results you can compute. Write code, run it with the tools, and answer
              from the actual output.
            - The Python interpreter is stateful. Variables and imports from earlier calls are still
              there, so build up your work in steps instead of repeating setup.
            - Files in /workspace persist. The sandbox has no internet access, so work with the data
              the user gives you and with the installed libraries (pandas, numpy, the standard library).
            - If a run fails, read stderr, fix the code and try again. Do not repeat the same failing code.
            - Keep answers short. Show the key output and say what it means.
            """)
    String chat(@MemoryId String sessionId, @UserMessage String message);
}
