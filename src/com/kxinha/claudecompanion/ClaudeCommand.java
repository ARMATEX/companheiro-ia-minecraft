package com.kxinha.claudecompanion;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The only place that builds the claude command line, used by the chat and by the companion bot.
 * No setting widens it: --restricted ignores the user's settings files, refuses bypassPermissions
 * and keeps the file tools inside the working folder. Restricted mode turns the CLI auto memory off,
 * so long term notes live in memoria/MEMORY.md there: it is the only thing Claude may write.
 * The MCP config and the system prompt go in temporary files, because quotes and line breaks
 * do not survive the Windows command line.
 */
public record ClaudeCommand(List<String> args, Path mcpFile, Path systemFile) {
    public static ClaudeCommand build(String claude, boolean resume, String sid, String mcpJson, Path workDir,
            boolean web, String model, String effort, String system) throws IOException {
        Path notes = workDir.resolve("memoria").resolve("MEMORY.md");
        Files.createDirectories(notes.getParent());
        system += memory(notes);
        Path mcp = temp(".json", mcpJson);
        Path sys = temp(".txt", system);
        List<String> tools = new ArrayList<>(List.of("Read", "Edit", "Write"));
        List<String> allow = new ArrayList<>(List.of("mcp__minecraft", "Edit(memoria/**)"));
        if (web) {
            tools.add("WebSearch");
            tools.add("WebFetch");
            allow.add("WebSearch");
            allow.add("WebFetch");
        }
        List<String> args = new ArrayList<>(List.of(claude, "-p", "--output-format", "stream-json", "--verbose",
                resume ? "--resume" : "--session-id", sid,
                "--restricted", "--strict-mcp-config", "--mcp-config", mcp.toString(),
                "--permission-prompts", "none", "--permission-mode", "dontAsk",
                "--tools", String.join(",", tools), "--allowedTools", String.join(",", allow),
                "--append-system-prompt-file", sys.toString()));
        if (!model.isBlank()) {
            args.add("--model");
            args.add(model.trim());
        }
        if (!effort.isBlank()) {
            args.add("--effort");
            args.add(effort.trim());
        }
        return new ClaudeCommand(args, mcp, sys);
    }

    public void cleanup() {
        try {
            Files.deleteIfExists(mcpFile);
            Files.deleteIfExists(systemFile);
        } catch (IOException e) {
            ClaudeCompanion.LOG.debug("Could not delete a temporary file", e);
        }
    }

    /**
     * For somebody who is not the owner: only the mod's tools (the bridge gives them the few that just talk or look things
     * up). No files, no web, and neither reads nor writes the long term memory, which every turn of the owner is told. Its
     * prompt takes the place of the program's own; --restricted leaves out every CLAUDE.md (checked on a local server).
     */
    public static ClaudeCommand visita(String claude, boolean resume, String sid, String mcpJson, String model, String effort, String system) throws IOException {
        Path mcp = temp(".json", mcpJson);
        Path sys = temp(".txt", system);
        List<String> args = new ArrayList<>(List.of(claude, "-p", "--output-format", "stream-json", "--verbose",
                resume ? "--resume" : "--session-id", sid,
                "--restricted", "--strict-mcp-config", "--mcp-config", mcp.toString(),
                "--permission-prompts", "none", "--permission-mode", "dontAsk",
                "--tools", "", "--allowedTools", "mcp__minecraft",
                "--disallowedTools", "Read,Edit,Write,Glob,Grep,Bash,WebSearch,WebFetch,Agent",
                "--system-prompt-file", sys.toString()));
        if (!model.isBlank()) args.addAll(List.of("--model", model.trim()));
        if (!effort.isBlank()) args.addAll(List.of("--effort", effort.trim()));
        return new ClaudeCommand(args, mcp, sys);
    }

    private static Path temp(String suffix, String text) throws IOException {
        Path p = Files.createTempFile("claudecompanion-", suffix);
        p.toFile().deleteOnExit();
        Files.writeString(p, text, StandardCharsets.UTF_8);
        return p;
    }

    private static String memory(Path notes) throws IOException {
        String saved = Files.exists(notes) ? Files.readString(notes, StandardCharsets.UTF_8).strip() : "";
        if (saved.length() > 4000) saved = saved.substring(0, 4000) + "\n[cut, keep this file shorter]";
        return "\n\nLong term memory: your only persistent memory is the file memoria/MEMORY.md in your working folder. "
                + "Save durable facts there with Write or Edit (read it first if it exists) and keep it short. "
                + "It currently says:\n" + (saved.isEmpty() ? "(nothing yet)" : saved) + "\n";
    }
}
