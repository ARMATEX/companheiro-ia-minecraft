package com.kxinha.claudecompanion;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/** Loader independent config stored in config/claudecompanion.properties. Edits to the file apply on the next request. */
public final class Config {
    public static volatile String claudeCommand = "";
    public static volatile String workingDir = "";
    public static volatile String model = "";
    public static volatile String effort = "";
    public static volatile int timeoutSeconds = 600;
    public static volatile String extraInstructions = "";
    public static volatile List<String> chatPrefixes = List.of("@claude", "@c");
    public static volatile boolean showToolCalls = true;
    public static volatile List<String> allowedPlayers = List.of();
    public static volatile boolean allowWeb = false;
    public static volatile boolean allowCommands = false;

    public static volatile String botName = "Claude";
    public static volatile String botModel = "sonnet";
    public static volatile String botEffort = "low";
    public static volatile String botWorkingDir = "";
    public static volatile boolean botAllowWeb = false;
    public static volatile int botTurnTimeoutSeconds = 900;
    public static volatile String botExtraInstructions = "";
    public static volatile boolean botDefend = true;
    public static volatile boolean botDigForPaths = true;
    public static volatile int botMaxPathNodes = 40000;
    public static volatile boolean botSprint = true;
    public static volatile boolean botUseBow = true;
    public static volatile boolean botUseShield = true;
    public static volatile int botDeathMemory = 5;
    public static volatile int iaPorHora = 10;
    public static volatile boolean botAutoTorch = true;
    /** Developer task panel: a local read-only web page (127.0.0.1 only). Off by default. */
    public static volatile boolean devPainel = false;
    public static volatile int devPainelPorta = 25599;
    /** Activity diary (JSONL + txt per day in the world folder). On by default. */
    public static volatile boolean diarioAtividade = true;
    /** Also write what players say to the bot into the diary. Off: only who spoke and the length. */
    public static volatile boolean diarioChat = false;
    /** Skin of new companions: claude, none, or a Minecraft player name. */
    public static volatile String botSkin = "claude";
    /** never, dimension or far. */
    public static volatile String botTeleport = "never";
    public static volatile int botTeleportDistance = 48;
    public static volatile double botFollowDistance = 3.0;

    private static Path file;
    private static long lastModified = Long.MIN_VALUE;

    private Config() {}

    public static synchronized void init(Path configDir) {
        file = configDir.resolve("claudecompanion.properties");
        if (Files.exists(file)) reloadIfChanged();
        save();
    }

    public static synchronized void reloadIfChanged() {
        if (file == null || !Files.exists(file)) return;
        try {
            long mod = Files.getLastModifiedTime(file).toMillis();
            if (mod == lastModified) return;
            Properties p = new Properties();
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(r);
            }
            claudeCommand = p.getProperty("claudeCommand", claudeCommand).trim();
            workingDir = p.getProperty("workingDir", workingDir).trim();
            model = p.getProperty("model", model).trim();
            effort = p.getProperty("effort", effort).trim();
            timeoutSeconds = clamp(parseInt(p.getProperty("timeoutSeconds"), timeoutSeconds), 30, 7200);
            extraInstructions = p.getProperty("extraInstructions", extraInstructions).trim();
            chatPrefixes = list(p.getProperty("chatPrefixes"), chatPrefixes);
            showToolCalls = parseBool(p.getProperty("showToolCalls"), showToolCalls);
            allowedPlayers = list(p.getProperty("allowedPlayers"), allowedPlayers);
            allowWeb = parseBool(p.getProperty("allowWeb"), allowWeb);
            allowCommands = parseBool(p.getProperty("allowCommands"), allowCommands);
            String bn = p.getProperty("botName", botName).trim();
            if (bn.matches("[A-Za-z0-9_]{3,16}")) botName = bn;
            botModel = p.getProperty("botModel", botModel).trim();
            botEffort = p.getProperty("botEffort", botEffort).trim();
            botWorkingDir = p.getProperty("botWorkingDir", botWorkingDir).trim();
            botAllowWeb = parseBool(p.getProperty("botAllowWeb"), botAllowWeb);
            botTurnTimeoutSeconds = clamp(parseInt(p.getProperty("botTurnTimeoutSeconds"), botTurnTimeoutSeconds), 60, 7200);
            botExtraInstructions = p.getProperty("botExtraInstructions", botExtraInstructions).trim();
            botDefend = parseBool(p.getProperty("botDefend"), botDefend);
            botDigForPaths = parseBool(p.getProperty("botDigForPaths"), botDigForPaths);
            botMaxPathNodes = clamp(parseInt(p.getProperty("botMaxPathNodes"), botMaxPathNodes), 2000, 400000);
            botSprint = parseBool(p.getProperty("botSprint"), botSprint);
            botUseBow = parseBool(p.getProperty("botUseBow"), botUseBow);
            botUseShield = parseBool(p.getProperty("botUseShield"), botUseShield);
            botAutoTorch = parseBool(p.getProperty("botAutoTorch"), botAutoTorch);
            devPainel = parseBool(p.getProperty("devPainel"), devPainel);
            devPainelPorta = clamp(parseInt(p.getProperty("devPainelPorta"), devPainelPorta), 1024, 65535);
            diarioAtividade = parseBool(p.getProperty("diarioAtividade"), diarioAtividade);
            diarioChat = parseBool(p.getProperty("diarioChat"), diarioChat);
            botDeathMemory = clamp(parseInt(p.getProperty("botDeathMemory"), botDeathMemory), 0, 20);
            iaPorHora = clamp(parseInt(p.getProperty("iaPorHora"), iaPorHora), 0, 200);
            String skin = p.getProperty("botSkin", botSkin).trim();
            if (skin.equalsIgnoreCase("claude") || skin.equalsIgnoreCase("none") || skin.matches("[A-Za-z0-9_]{3,16}")) botSkin = skin;
            String tp = p.getProperty("botTeleport", botTeleport).trim().toLowerCase(java.util.Locale.ROOT);
            if (tp.equals("never") || tp.equals("dimension") || tp.equals("far")) botTeleport = tp;
            botTeleportDistance = clamp(parseInt(p.getProperty("botTeleportDistance"), botTeleportDistance), 12, 512);
            botFollowDistance = Math.max(1.5, Math.min(16, parseInt(p.getProperty("botFollowDistance"), (int) botFollowDistance)));
            lastModified = mod;
        } catch (IOException | RuntimeException e) {
            ClaudeCompanion.LOG.warn("Could not read {}", file, e);
        }
    }

    public static synchronized void save() {
        if (file == null) return;
        StringBuilder b = new StringBuilder();
        b.append("# Claude Companion config. Changes apply on the next message to Claude, no restart needed.\n\n");
        entry(b, "claudeCommand", claudeCommand,
                "Path to the claude executable. Empty means search PATH, ~/.local/bin and ~/.claude/local.");
        entry(b, "workingDir", workingDir,
                "Folder Claude runs in. Its long term notes are in memoria/MEMORY.md inside it.",
                "Empty means <game folder>/claudecompanion/chat.",
                "Claude can read every file inside this folder, so never point it at your home folder.");
        entry(b, "model", model,
                "Model alias (opus, sonnet, haiku, fable) or full model name. Empty uses your Claude Code default.",
                "Can also be changed in game with /claude model <name>.");
        entry(b, "effort", effort,
                "Reasoning effort: low, medium, high, xhigh, max. Empty uses the default.",
                "Can also be changed in game with /claude effort <level>.");
        entry(b, "timeoutSeconds", String.valueOf(timeoutSeconds),
                "A single request is cancelled after this many seconds (30 to 7200).");
        entry(b, "extraInstructions", extraInstructions,
                "Extra text added to the instructions Claude gets at the start of every new conversation.");
        entry(b, "chatPrefixes", String.join(",", chatPrefixes),
                "Comma separated. Chat messages starting with one of these go privately to Claude.");
        entry(b, "showToolCalls", String.valueOf(showToolCalls),
                "Show a short gray line in chat for every action Claude takes.");
        entry(b, "allowedPlayers", String.join(",", allowedPlayers),
                "Comma separated player names or UUIDs allowed to talk to Claude.",
                "The singleplayer world owner and the server console are always allowed.",
                "On a dedicated server nobody else is allowed unless listed. Anyone listed gets operator power through Claude.");
        entry(b, "allowWeb", String.valueOf(allowWeb),
                "Let Claude use WebSearch and WebFetch (wikis, modpack guides).");
        entry(b, "allowCommands", String.valueOf(allowCommands),
                "Let the /claude chat run server commands with operator power (give, tp, fill and so on).",
                "The companion bot never runs commands.");
        b.append("# Companion bot (/claude spawn). It is a separate player with its own Claude conversation and memory.\n\n");
        entry(b, "botName", botName,
                "Default name for /claude spawn, 3 to 16 letters, digits or underscores.");
        entry(b, "botModel", botModel,
                "Model for the bot (sonnet, haiku, opus, fable or a full name). Empty uses your Claude Code default.",
                "Can also be changed in game with /claude bot model <name>.");
        entry(b, "botEffort", botEffort,
                "Reasoning effort for the bot: low, medium, high, xhigh, max. Empty uses the default.",
                "Can also be changed in game with /claude bot effort <level>.");
        entry(b, "botWorkingDir", botWorkingDir,
                "Folder the bot's Claude runs in, with its notes in memoria/MEMORY.md. Empty means <game folder>/claudecompanion/bot.");
        entry(b, "botAllowWeb", String.valueOf(botAllowWeb),
                "Let the bot use WebSearch and WebFetch (wikis, modpack guides).");
        entry(b, "botTurnTimeoutSeconds", String.valueOf(botTurnTimeoutSeconds),
                "One bot turn is cancelled after this many seconds (60 to 7200). There is no limit on the number of turns.");
        entry(b, "botExtraInstructions", botExtraInstructions,
                "Extra text added to the bot's instructions, for example a personality or house rules.");
        entry(b, "botDefend", String.valueOf(botDefend),
                "Fight monsters that attack the bot or its owner, run from creepers and Wardens, and back off to heal when nearly dead without a weapon.");
        entry(b, "botDigForPaths", String.valueOf(botDigForPaths),
                "Allow digging through natural blocks when walking somewhere. Player builds are never dug through.");
        entry(b, "botMaxPathNodes", String.valueOf(botMaxPathNodes),
                "Path search limit per leg (2000 to 400000). Higher finds longer paths but costs more server time.");
        entry(b, "botSprint", String.valueOf(botSprint),
                "Sprint on long straight paths.");
        entry(b, "botUseBow", String.valueOf(botUseBow),
                "Shoot creepers, skeletons, flying mobs and mobs it cannot reach with a bow, when it carries one with arrows.");
        entry(b, "botUseShield", String.valueOf(botUseShield),
                "Put a carried shield in the off hand and raise it between swings, against arrows and when cornered by a creeper.");
        entry(b, "botDeathMemory", String.valueOf(botDeathMemory),
                "How many recent deaths (cause, place, what it was doing) are shown to the bot every turn so it avoids repeating them (0 to 20, 0 turns it off).");
        entry(b, "iaPorHora", String.valueOf(iaPorHora),
                "Most calls to the AI per hour that you did not ask for (going on by itself), and also the most for each other player (0 to 200). What you ask for has no limit.");
        entry(b, "botAutoTorch", String.valueOf(botAutoTorch),
                "Place torches it carries on the floor when it walks through dark places (caves, unlit rooms), never while fighting.");
        entry(b, "devPainel", String.valueOf(devPainel),
                "Developer task panel: a read-only web page on this computer only (127.0.0.1) with every task, its timeline and an analysis.",
                "Applies when the world opens. /claude painel shows the link (it has a random token) to the bot owner.");
        entry(b, "devPainelPorta", String.valueOf(devPainelPorta),
                "Port of the developer task panel (1024 to 65535).");
        entry(b, "diarioAtividade", String.valueOf(diarioAtividade),
                "Activity diary: every block, item, task change and AI turn of the bots, in <world>/claudecompanion/logs (one .jsonl and one .txt per day, at most 50 MB).",
                "Applies when the world opens. /claude log [n] shows the last entries of your bot to the world host or an operator.");
        entry(b, "diarioChat", String.valueOf(diarioChat),
                "Also write in the diary what players say to the bots. Off: only who spoke and how long the message was.");
        entry(b, "botSkin", botSkin,
                "Skin of new companions. claude (default) is the Claude skin, none the default Steve or Alex look, or a Minecraft player name to copy that skin.",
                "Change the skin of the current companion in game with /claude bot skin <claude|none|player name>.");
        entry(b, "botTeleport", botTeleport,
                "never (default) means the bot always walks, like a real player, and never jumps to you on its own.",
                "dimension lets it teleport to you only when you are in another dimension and it is following you.",
                "far also teleports it while following when it is farther than botTeleportDistance or cannot find a way to you.",
                "/claude spawn always brings it next to you, that is the way to call it on purpose.");
        entry(b, "botTeleportDistance", String.valueOf(botTeleportDistance),
                "Distance in blocks for botTeleport=far (12 to 512).");
        entry(b, "botFollowDistance", String.valueOf((int) botFollowDistance),
                "How close the bot stays when following (2 to 16).");
        try {
            Files.createDirectories(file.getParent());
            try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                w.write(b.toString());
            }
            lastModified = Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            ClaudeCompanion.LOG.warn("Could not write {}", file, e);
        }
    }

    private static void entry(StringBuilder b, String key, String value, String... comments) {
        for (String c : comments) b.append("# ").append(c).append('\n');
        b.append(key).append('=').append(escape(value)).append("\n\n");
    }

    private static String escape(String v) {
        StringBuilder o = new StringBuilder();
        for (char c : v.toCharArray()) {
            switch (c) {
                case '\\' -> o.append("\\\\");
                case '\n' -> o.append("\\n");
                case '\r' -> { }
                default -> {
                    if (c > 0x7e || c < 0x20) o.append(String.format("\\u%04x", (int) c));
                    else o.append(c);
                }
            }
        }
        return o.toString();
    }

    private static List<String> list(String v, List<String> def) {
        if (v == null) return def;
        List<String> out = new ArrayList<>();
        for (String s : v.split(",")) if (!s.isBlank()) out.add(s.trim());
        return List.copyOf(out);
    }

    private static int parseInt(String v, int def) {
        try {
            return v == null ? def : Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean parseBool(String v, boolean def) {
        if (v == null) return def;
        String s = v.trim().toLowerCase(java.util.Locale.ROOT);
        return Arrays.asList("true", "yes", "1", "on").contains(s) || (!Arrays.asList("false", "no", "0", "off").contains(s) && def);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
