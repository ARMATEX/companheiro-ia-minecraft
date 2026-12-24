package com.kxinha.claudecompanion.bot;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.Config;
import com.kxinha.claudecompanion.Msg;
import com.kxinha.claudecompanion.SessionManager;
import com.mojang.authlib.GameProfile;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.LevelResource;

/** Owns every companion bot in the world: spawning, saving, chat routing and the in game commands. */
public final class BotManager {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static volatile BotManager instance;

    /** What is saved per bot in world/claudecompanion/bots.json. */
    static final class Record {
        UUID owner;
        String ownerName = "";
        String name = "Claude";
        UUID uuid;
        String goal = "";
        boolean goalActive;
        /** The owner's own words for it, null when only the AI's are known: the list of items is read from these. */
        String goalFala;
        /** Goals a newer one was put in front of, oldest first: they come back when it is finished. */
        List<String> objetivosAntes = new ArrayList<>();
        String notes = "";
        /** Deaths hungry and without food: the cases behind its rule about it (Licoes). */
        int mortesSemComida;

        void guardarObjetivo() {
            if (objetivosAntes == null) objetivosAntes = new ArrayList<>();
            objetivosAntes.remove(goal);
            objetivosAntes.add(goal);
        }

        /** Asked for again: it does not wait behind another any more. True when it did. */
        boolean tirarDaPilha(String objetivo) {
            return objetivosAntes != null && objetivosAntes.remove(objetivo);
        }

        /** This goal waits for the active one to be over. */
        boolean esperando(String objetivo) {
            return objetivo != null && objetivosAntes != null && objetivosAntes.contains(objetivo);
        }

        /** The one in front waits (at the back of the pile) and the newest of the others that will do goes on; null when none does. */
        String outroObjetivo(java.util.function.Predicate<String> serve) {
            if (objetivosAntes == null) return null;
            for (int i = objetivosAntes.size() - 1; i >= 0; i--) if (serve.test(objetivosAntes.get(i))) {
                String outro = objetivosAntes.remove(i);
                objetivosAntes.add(0, goal);
                goalFala = null;
                return goal = outro;
            }
            return null;
        }

        /** The goal before this one, taken off the pile; empty when there is none. */
        String objetivoAnterior() {
            return objetivosAntes == null || objetivosAntes.isEmpty() ? "" : objetivosAntes.remove(objetivosAntes.size() - 1);
        }

        boolean active = true;
        boolean follow = true;
        /** claude, none, or the player name the skin was copied from. */
        String skin = "claude";
        String skinValue = "";
        String skinSignature = "";
        /** Most recent last. */
        List<String> deaths = new ArrayList<>();
        /** Old bodyguard flag: read once from old files and turned into idle mode "guarda" (the command was removed). */
        boolean guard;
        /** Idle mode (ModoIdle): seguir (default), ficar, casa, guarda. Missing in old files = seguir. */
        String idleModo = "seguir";
        int idleRaio = com.kxinha.claudecompanion.idle.ModoIdle.RAIO_PADRAO;
        /** Home marked with /claude idle casa definir (casaDim empty = none). */
        String casaDim = "";
        int casaX, casaY, casaZ;
        /** Post of the "ficar" mode: where the bot stood when the mode was set. */
        String postoDim = "";
        int postoX, postoY, postoZ;
        /** Useful blocks it has seen (crafting tables, furnaces, chests, beds...), kept up to date as it walks by. */
        List<Place> places = new ArrayList<>();
    }

    /** A remembered useful block. */
    static final class Place {
        String kind = "";
        String dim = "";
        int x, y, z;
        /** What was inside last time, for containers. */
        String note = "";
    }

    static int maxDeaths() {
        return Math.max(1, Config.botDeathMemory);
    }

    private final MinecraftServer server;
    private final SessionManager sessions;
    private final Path file;
    private final List<Record> records = new ArrayList<>();
    /** Live brains by owner. */
    private final Map<UUID, Bot> bots = new ConcurrentHashMap<>();
    /** Bots taken out of the world so the humans can skip the night, by owner, with the level they napped in. */
    private final Map<UUID, ServerLevel> napping = new ConcurrentHashMap<>();
    /** Since when a bot in the idle mode casa is being given time to lie down before it naps, by owner. */
    private final Map<UUID, Integer> deitando = new ConcurrentHashMap<>();
    private static final int DEITAR_TICKS = 200;
    private int ticks;
    final Watch watch;

    public BotManager(MinecraftServer server, SessionManager sessions) {
        this.server = server;
        this.sessions = sessions;
        this.file = server.getWorldPath(LevelResource.ROOT).resolve("claudecompanion").resolve("bots.json");
        load();
        Atividade.abrir(server);
        Construcoes26.abrir(server);
        PainelBot.iniciar(server);
        watch = new Watch(server);
        instance = this;
    }

    public static boolean isBot(UUID id) {
        BotManager m = instance;
        if (m == null || id == null) return false;
        synchronized (m.records) {
            for (Record r : m.records) if (id.equals(r.uuid)) return true;
        }
        return false;
    }

    /** Owner uuid and name of a bot, or null when the id is not a bot. */
    public static Map.Entry<UUID, String> ownerOf(UUID id) {
        BotManager m = instance;
        if (m == null || id == null) return null;
        synchronized (m.records) {
            for (Record r : m.records) if (id.equals(r.uuid)) return Map.entry(r.owner, r.ownerName);
        }
        return null;
    }

    static BotManager get() {
        return instance;
    }

    MinecraftServer server() {
        return server;
    }

    SessionManager sessions() {
        return sessions;
    }

    /** The live bot whose fake player has this UUID. */
    Bot byPlayer(UUID id) {
        for (Bot b : bots.values()) if (b.id().equals(id)) return b;
        return null;
    }

    // Persistence

    private void load() {
        if (!Files.exists(file)) return;
        try {
            readRecords(file);
        } catch (IOException | RuntimeException e) {
            // Half written or damaged: the previous good version is kept as .bak by save().
            Path bak = file.resolveSibling("bots.json.bak");
            ClaudeCompanion.LOG.warn("AVISO {} ilegivel ({}), restaurando do .bak", file, e.toString());
            try {
                records.clear();
                readRecords(bak);
                ClaudeCompanion.LOG.warn("AVISO restaurado do .bak: {}", bak);
            } catch (IOException | RuntimeException e2) {
                ClaudeCompanion.LOG.warn("Could not read {} nor its .bak", file, e2);
            }
        }
    }

    private void readRecords(Path f) throws IOException {
        try (Reader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            List<Record> l = GSON.fromJson(r, new TypeToken<List<Record>>() {}.getType());
            if (l == null) throw new IOException("empty file");
            for (Record rec : l) if (rec != null && rec.owner != null && rec.uuid != null && rec.name != null) {
                if (rec.idleModo == null || com.kxinha.claudecompanion.idle.ModoIdle.Modo.de(rec.idleModo) == null) rec.idleModo = "seguir";
                if (rec.casaDim == null) rec.casaDim = "";
                if (rec.postoDim == null) rec.postoDim = "";
                if (rec.guard) { // old /claude bot guard: now the idle mode "guarda"
                    rec.idleModo = "guarda";
                    rec.guard = false;
                }
                records.add(rec);
            }
        }
    }

    void save() {
        List<Record> copy;
        synchronized (records) {
            copy = new ArrayList<>(records);
        }
        try {
            // Written right away (deaths are in here): .tmp, keep the last readable copy as .bak, swap in one step.
            com.kxinha.claudecompanion.portas.Armazem.gravarJa(file, GSON.toJson(copy), f -> {
                try {
                    readCheck(f);
                    return true;
                } catch (IOException | RuntimeException bad) {
                    ClaudeCompanion.LOG.warn("AVISO {} estava ilegivel, o .bak anterior foi mantido", f);
                    return false;
                }
            });
        } catch (IOException e) {
            ClaudeCompanion.LOG.warn("Could not save {}", file, e);
        }
    }

    private static void readCheck(Path f) throws IOException {
        try (Reader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            if (GSON.fromJson(r, List.class) == null) throw new IOException("empty file");
        }
    }

    private Record record(UUID owner) {
        synchronized (records) {
            for (Record r : records) if (r.owner.equals(owner)) return r;
        }
        return null;
    }

    // Ticking

    public void tick() {
        ticks++;
        for (Bot b : bots.values()) {
            try {
                Atividade.noTick(b);
                b.tick();
            } catch (RuntimeException e) {
                ClaudeCompanion.LOG.warn("Claude Companion bot failed to tick", e);
            } finally {
                Atividade.noTick(null);
            }
        }
        try {
            watch.tick(this);
        } catch (RuntimeException e) {
            ClaudeCompanion.LOG.warn("Claude Companion watch camera failed to tick", e);
        }
        if (ticks % 20 == 0) presence();
        if (ticks % 20 == 5) for (Bot b : bots.values()) {
            try {
                PainelBot.tick(b);
            } catch (RuntimeException e) {
                ClaudeCompanion.LOG.debug("painel failed", e);
            }
        }
    }

    /** Spawns bots when their owner is online, removes them when the owner leaves, naps while humans sleep. */
    private void presence() {
        List<Record> copy;
        synchronized (records) {
            copy = new ArrayList<>(records);
        }
        for (Record r : copy) {
            if (!r.active) continue;
            ServerPlayer owner = server.getPlayerList().getPlayer(r.owner);
            ServerPlayer bot = server.getPlayerList().getPlayer(r.uuid);
            ServerLevel napLevel = napping.get(r.owner);
            if (owner == null) {
                napping.remove(r.owner);
                if (bot != null) {
                    Bot b = bots.get(r.owner);
                    if (b != null) b.session.cancel();
                    removePlayer(bot, "owner left");
                }
                continue;
            }
            if (napLevel != null) {
                if (!humansAsleep(napLevel)) {
                    napping.remove(r.owner);
                    placeInWorld(r, owner, false);
                }
                continue;
            }
            if (bot == null) {
                placeInWorld(r, owner, false);
                continue;
            }
            if (bot.isSleeping() || bot.isDeadOrDying() || !humansAsleep(bot.level())) deitando.remove(r.owner);
            else {
                Bot b = bots.get(r.owner);
                // Idle mode casa with a bed at home: it gets up to 10 s to lie down; the usual nap only if it does not.
                if (b != null && b.idle.vaiDeitar(b, bot) && ticks - deitando.computeIfAbsent(r.owner, k -> ticks) < DEITAR_TICKS) continue;
                deitando.remove(r.owner);
                if (b != null) b.stopCurrent(bot, "napping while everyone sleeps");
                napping.put(r.owner, bot.level());
                removePlayer(bot, "napping");
            }
        }
    }

    private boolean humansAsleep(ServerLevel lvl) {
        int humans = 0;
        for (ServerPlayer p : lvl.players()) {
            if (isBot(p.getUUID()) || p.isSpectator()) continue;
            humans++;
            if (!p.isSleeping()) return false;
        }
        return humans > 0;
    }

    /** bring: put it next to the owner (on /claude spawn or the first time). Otherwise it comes back where it was. */
    private void placeInWorld(Record r, ServerPlayer owner, boolean bring) {
        if (server.getPlayerList().getPlayer(r.uuid) != null) return;
        try {
            boolean known = Files.exists(server.getWorldPath(LevelResource.PLAYER_DATA_DIR).resolve(r.uuid + ".dat"));
            ServerPlayer p = BotCompat.spawn(server, owner.level(), Skins.profile(r));
            p.setGameMode(GameType.SURVIVAL);
            ModCompat.joined(p);
            if (bring || !known) Actions.teleportNear(p, owner);
            bots.computeIfAbsent(r.owner, k -> new Bot(server, this, r));
        } catch (Exception e) {
            ClaudeCompanion.LOG.error("Claude Companion could not spawn the bot", e);
            r.active = false;
            save();
            owner.sendSystemMessage(Msg.error("Could not spawn " + r.name + ": " + e + ". Check latest.log."));
        }
    }

    private void removePlayer(ServerPlayer bot, String reason) {
        Bot b = byPlayer(bot.getUUID());
        if (b != null) {
            b.tasks.leaving();
            b.nav.stop(bot);
        }
        try {
            BotCompat.disconnect(bot, reason);
        } catch (RuntimeException e) {
            ClaudeCompanion.LOG.warn("Claude Companion could not remove the bot cleanly", e);
        }
        ServerPlayer still = server.getPlayerList().getPlayer(bot.getUUID());
        if (still != null) {
            ClaudeCompanion.LOG.warn("Claude Companion bot was still listed after disconnecting, removing it directly");
            server.getPlayerList().remove(still);
        }
    }

    public void shutdown() {
        watch.shutdown();
        for (Bot b : bots.values()) {
            b.session.close();
            // The world is saved after this event: copy the queue while the bot and its backpack are still here.
            if (b.player() != null) b.tasks.leaving();
            ServerPlayer p = b.player();
            if (p != null) removePlayer(p, "server stopping");
        }
        bots.clear();
        napping.clear();
        save();
        PainelBot.parar();
        Construcoes26.fechar();
        Atividade.fechar();
        if (instance == this) instance = null;
    }

    /** /claude tarefas | /claude tarefa prioridade <n> <0-5> | /claude tarefa remover <n>. Sender is checked by the queue. */
    public List<String> tarefaCommand(Bot b, UUID sender, String cmd, String rest) {
        if (cmd.equals("tarefas")) return b.tasks.listar(this::playerName);
        String[] a = rest.split("\\s+");
        try {
            if (a.length == 3 && a[0].equalsIgnoreCase("prioridade"))
                return List.of(b.tasks.prioridade(sender, Long.parseLong(a[1].replace("#", "")), Integer.parseInt(a[2])));
            if (a.length == 2 && a[0].equalsIgnoreCase("remover"))
                return List.of(b.tasks.remover(sender, Long.parseLong(a[1].replace("#", ""))));
        } catch (NumberFormatException e) {
            return List.of("Use a task number, like /claude tarefa remover 3.");
        }
        return List.of("Use /claude tarefas, /claude tarefa prioridade <n> <0-5> or /claude tarefa remover <n>.");
    }

    /**
     * /claude idle [seguir|ficar|casa|guarda] [raio N] | casa definir [bot] | raio N. Handled by the mod, no AI turn.
     * Only for the player's own bot (the command finds the bot by the sender).
     */
    void idleCommand(ServerPlayer player, Bot b, String rest) {
        if (b == null) {
            info(player, "You have no companion in the world.");
            return;
        }
        String[] a = rest.trim().isEmpty() ? new String[0] : rest.trim().split("\\s+");
        if (a.length == 0) {
            info(player, b.idle.mostrar(b));
            return;
        }
        String s0 = a[0].toLowerCase(Locale.ROOT);
        if (s0.equals("raio") && a.length >= 2) {
            try {
                info(player, b.idle.raio(b, Integer.parseInt(a[1]), player.getUUID()));
            } catch (NumberFormatException e) {
                info(player, "Use /claude idle raio <2-32>.");
            }
            return;
        }
        if (s0.equals("casa") && a.length >= 2 && a[1].toLowerCase(Locale.ROOT).equals("definir")) {
            boolean doBot = a.length >= 3 && a[2].toLowerCase(Locale.ROOT).equals("bot");
            info(player, b.idle.definirCasa(b, player, doBot, "comando"));
            return;
        }
        var m = com.kxinha.claudecompanion.idle.ModoIdle.Modo.de(s0);
        if (m == null) {
            info(player, "Use /claude idle <seguir|ficar|casa|guarda> [raio N], /claude idle casa definir [bot] or /claude idle raio N.");
            return;
        }
        info(player, b.idle.definir(b, m, Idle.raioDe(a, 1), "comando", player.getUUID()));
    }

    /** Singleplayer/LAN host or operator (level 2): the only ones who see the activity log and the developer panel. */
    private boolean hostOuOp(ServerPlayer p) {
        return server.isSingleplayerOwner(p.nameAndId())
                || p.createCommandSourceStack().permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER);
    }

    /** /claude log [n]: the last n entries of this player's bot only (default 10, at most 50). */
    static List<String> logCommand(String bot, String rest) {
        var d = Atividade.diario();
        if (d == null) return List.of("The activity diary is off (diarioAtividade=false in the config).");
        int n = 10;
        try {
            if (!rest.isBlank()) n = Math.max(1, Math.min(50, Integer.parseInt(rest.trim())));
        } catch (NumberFormatException e) {
            return List.of("Use /claude log [n], like /claude log 20.");
        }
        List<String> out = new ArrayList<>();
        out.add("Last " + n + " of " + bot + " (" + d.medidas() + "):");
        for (var e : d.ultimas(n, com.kxinha.claudecompanion.diario.Frases.doBot(bot))) out.add(com.kxinha.claudecompanion.diario.DiarioAtividade.texto(e, java.time.ZoneId.systemDefault()));
        return out;
    }

    private String playerName(UUID id) {
        ServerPlayer p = server.getPlayerList().getPlayer(id);
        if (p != null) return p.getGameProfile().name();
        synchronized (records) {
            for (Record r : records) if (r.owner.equals(id)) return r.ownerName;
        }
        return id.toString().substring(0, 8);
    }

    /** The block of theirs that was at this spot is gone, or somebody put another one there: no task takes it down any more. */
    static void semCredito(net.minecraft.core.BlockPos pos) {
        BotManager m = instance;
        if (m == null) return;
        for (Bot b : m.bots.values()) {
            b.tasks.semCredito(pos.asLong());
            b.viver.semCredito(pos.asLong());
        }
    }

    /** The bot with this player id, or null. */
    static Bot botDe(UUID id) {
        BotManager m = instance;
        return m == null ? null : m.byPlayer(id);
    }

    /** A player is about to die, items still in the backpack. Server thread. */
    public static void beforeDeath(ServerPlayer p) {
        BotManager m = instance;
        if (m == null || p == null) return;
        Bot b = m.byPlayer(p.getUUID());
        if (b != null) b.tasks.beforeDeath(p);
    }

    // Chat

    /** A public chat message. Routed to bots that should hear it. Server thread. */
    public void onChat(ServerPlayer sender, String text) {
        if (sender == null || text == null || text.isBlank() || isBot(sender.getUUID())) return;
        onChatFrom(sender.getUUID(), sender.getGameProfile().name(),
                sessions.allowed(sender.createCommandSourceStack(), sender), text);
    }

    /**
     * Same routing for any sender identity: the real chat event comes through here.
     * allowed is the server's permission to talk to the bots at all; only the owner may give controls and tasks.
     */
    public void onChatFrom(UUID senderId, String senderName, boolean allowed, String text) {
        if (senderId == null || text == null || text.isBlank() || isBot(senderId)) return;
        int humans = 0;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) if (!isBot(p.getUUID())) humans++;
        String lower = text.toLowerCase(Locale.ROOT);
        for (Bot b : bots.values()) {
            if (b.player() == null) continue;
            boolean owner = senderId.equals(b.rec.owner);
            boolean mention = lower.startsWith("@bot") || mentions(lower, b.name().toLowerCase(Locale.ROOT));
            if (!mention && (!owner || humans != 1)) {
                if (!owner && TaskQueue.exactControl(text) != null)
                    ClaudeCompanion.LOG.info("CONTROLE_RECUSADO solicitante={} frase={}", senderId, text.strip());
                continue;
            }
            String directed = stripLeadingMention(text, b.name());
            String control = TaskQueue.exactControl(directed);
            if (control != null) {
                if (owner || b.acesso.podePedir(senderId)) b.tasks.control(senderId, control);
                else ClaudeCompanion.LOG.info("CONTROLE_RECUSADO solicitante={} frase={}", senderId, directed);
                continue;
            }
            if (owner && b.tasks.repetiuOrdem(senderId, directed)) continue;
            // "modo casa|seguir|ficar|guarda": the idle mode, set by the mod without the AI; only the owner.
            var modo = com.kxinha.claudecompanion.idle.ModoIdle.frase(directed);
            if (modo != null) {
                if (owner) {
                    String r = b.idle.definir(b, modo, null, "frase", senderId);
                    ServerPlayer sp = server.getPlayerList().getPlayer(senderId);
                    if (sp != null) info(sp, r);
                } else ClaudeCompanion.LOG.info("CONTROLE_RECUSADO solicitante={} frase={}", senderId, directed);
                continue;
            }
            if (!owner && !allowed && !b.acesso.podePedir(senderId)) {
                b.semPermissao(senderId, senderName);
                continue;
            }
            ClaudeCompanion.LOG.info("PARA_IA solicitante={} texto={}", senderId, directed);
            if (owner) {
                b.session.cancel();
                b.viver.ouviu(directed);
                long revision = b.tasks.ownerMessage(directed);
                b.session.chat(senderId, senderName, text.trim(), revision);
            } else {
                b.session.chat(senderId, senderName, text.trim(), b.tasks.revision());
            }
        }
    }

    static String stripLeadingMention(String text, String botName) {
        String s = text.strip();
        int n = s.regionMatches(true, 0, "@bot", 0, 4) ? 4 : s.regionMatches(true, 0, botName, 0, botName.length()) ? botName.length() : 0;
        if (n == 0) return s;
        if (s.length() > n && Character.isLetterOrDigit(s.charAt(n))) return s;
        return s.substring(n).replaceFirst("^[\\s,:]+", "");
    }

    private static boolean mentions(String text, String name) {
        int i = text.indexOf(name);
        while (i >= 0) {
            boolean startOk = i == 0 || !Character.isLetterOrDigit(text.charAt(i - 1));
            int e = i + name.length();
            boolean endOk = e >= text.length() || !Character.isLetterOrDigit(text.charAt(e));
            if (startOk && endOk) return true;
            i = text.indexOf(name, i + 1);
        }
        return false;
    }

    /** A fake, invisible stand in player for console driven tests (see ClaudeCompanion.handle). */
    public static ServerPlayer testOwner(net.minecraft.server.MinecraftServer server, String name) {
        ServerPlayer p = server.getPlayerList().getPlayerByName(name);
        if (p != null) return p;
        p = BotCompat.spawn(server, server.overworld(), new GameProfile(net.minecraft.core.UUIDUtil.createOfflinePlayerUUID(name), name));
        p.setGameMode(net.minecraft.world.level.GameType.SPECTATOR);
        return p;
    }

    // Commands

    public static final List<String> COMMANDS = List.of("spawn", "despawn", "goal", "bot", "tarefas", "tarefa", "painel", "log", "idle", "permitir", "confiar", "proibir", "bau");
    public static final List<String> BOT_SUBS = List.of("help", "status", "stop", "new", "follow", "stay", "idle", "watch", "model", "effort", "skin");

    public static boolean isCommand(String first) {
        return COMMANDS.contains(first);
    }

    /** /claude spawn|despawn|goal|bot ... Server thread. */
    public void command(CommandSourceStack src, ServerPlayer player, String text) {
        String[] parts = text.trim().split("\\s+", 2);
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        String rest = parts.length > 1 ? parts[1].trim() : "";
        if (player == null) {
            src.sendFailure(Msg.error("Only a player can have a companion bot."));
            return;
        }
        Record r = record(player.getUUID());
        Bot b = bots.get(player.getUUID());
        switch (cmd) {
            case "spawn" -> spawn(player, r, rest);
            case "despawn" -> {
                if (r == null || !r.active) {
                    info(player, "You have no companion in the world.");
                    return;
                }
                r.active = false;
                save();
                if (b != null) {
                    b.session.close();
                    bots.remove(player.getUUID());
                }
                if (b != null) PainelBot.sair(b);
                napping.remove(player.getUUID());
                watch.botGone(r.uuid, r.name + " left, back to your own view.");
                ServerPlayer p = server.getPlayerList().getPlayer(r.uuid);
                if (p != null) removePlayer(p, "dismissed");
                info(player, r.name + " left. Their items and memory are kept, /claude spawn brings them back.");
            }
            case "idle" -> idleCommand(player, b, rest);
            case "permitir", "confiar", "proibir" -> {
                // A command run by an AI (run_command) is not the owner's word.
                if (com.kxinha.claudecompanion.GameTools.comandoDaIA()) src.sendFailure(Msg.error("Permissions are only changed by the player, by hand."));
                else if (b == null) info(player, "You have no companion in the world.");
                else info(player, b.acesso.comando(player, cmd, rest));
            }
            case "bau" -> {
                if (com.kxinha.claudecompanion.GameTools.comandoDaIA()) src.sendFailure(Msg.error("Chests are only freed by the player, by hand."));
                else info(player, b == null ? "You have no companion in the world." : Bau.comando(b, player, rest.toLowerCase(Locale.ROOT)));
            }
            case "tarefas", "tarefa" -> {
                if (b == null) {
                    info(player, "You have no companion in the world.");
                    return;
                }
                for (String line : tarefaCommand(b, player.getUUID(), cmd, rest)) info(player, line);
            }
            case "painel" -> {
                // Developer panel: only the world host or an operator. Off in the config = on for this session
                // only. Opens the browser when the game runs on this PC (integrated server, the world owner asked); the
                // clickable link always goes too, as plan B. Nothing is drawn in the game.
                var plano = com.kxinha.claudecompanion.painel.AbrirPainel.decidir(hostOuOp(player), server.isDedicatedServer(),
                        !server.isDedicatedServer() && server.isSingleplayerOwner(player.nameAndId()), PainelBot.web() != null);
                if (plano.como() == com.kxinha.claudecompanion.painel.AbrirPainel.Como.NEGADO) {
                    info(player, "Only the world host or an operator can use the developer panel.");
                    return;
                }
                if (r == null) {
                    info(player, "You have no companion.");
                    return;
                }
                var w = plano.ligarNaSessao() ? PainelBot.ligarNaSessao() : PainelBot.web();
                if (w == null) {
                    info(player, "The developer panel could not start on port " + Config.devPainelPorta + " (in use?). Change devPainelPorta in the config.");
                    return;
                }
                if (plano.como() == com.kxinha.claudecompanion.painel.AbrirPainel.Como.NAVEGADOR_E_LINK) {
                    try {
                        net.minecraft.util.Util.getPlatform().openUri(java.net.URI.create(w.url()));
                        ClaudeCompanion.LOG.info("PAINEL_DEV aberto no navegador");
                    } catch (RuntimeException e) {
                        ClaudeCompanion.LOG.warn("PAINEL_DEV nao abriu o navegador: {}", e.toString());
                    }
                }
                player.sendSystemMessage(net.minecraft.network.chat.Component.literal((plano.ligarNaSessao() ? "Developer panel on for this session (not saved). " : "")
                        + (plano.como() == com.kxinha.claudecompanion.painel.AbrirPainel.Como.NAVEGADOR_E_LINK ? "Opened in your browser; if not, click: " : "Developer panel (on the server's computer): "))
                        .append(net.minecraft.network.chat.Component.literal(w.url()).withStyle(s -> s.withColor(net.minecraft.ChatFormatting.AQUA).withUnderlined(true)
                                .withClickEvent(new net.minecraft.network.chat.ClickEvent.OpenUrl(java.net.URI.create(w.url()))))));
            }
            case "log" -> {
                if (!hostOuOp(player)) info(player, "Only the world host or an operator can read the activity log.");
                else if (r == null) info(player, "You have no companion.");
                else for (String line : logCommand(r.name, rest)) info(player, line);
            }
            case "goal" -> goal(player, r, b, rest);
            case "bot" -> bot(player, r, b, rest);
            default -> help(player);
        }
    }

    private void spawn(ServerPlayer player, Record r, String nameArg) {
        String name = nameArg.isEmpty() ? (r != null ? r.name : Config.botName) : nameArg;
        if (!name.matches("[A-Za-z0-9_]{3,16}")) {
            info(player, "The name must be 3 to 16 letters, digits or underscores.");
            return;
        }
        if (name.equalsIgnoreCase(player.getGameProfile().name())) {
            info(player, "Pick a name different from yours.");
            return;
        }
        ServerPlayer clash = server.getPlayerList().getPlayerByName(name);
        if (clash != null && (r == null || !clash.getUUID().equals(r.uuid))) {
            info(player, "A player called " + name + " is already online.");
            return;
        }
        if (r != null && r.active && server.getPlayerList().getPlayer(r.uuid) != null) {
            if (r.name.equalsIgnoreCase(name)) {
                Actions.teleportNear(server.getPlayerList().getPlayer(r.uuid), player);
                info(player, r.name + " is already here, I brought them next to you.");
                return;
            }
            info(player, "You already have " + r.name + ". Use /claude despawn first to swap companions.");
            return;
        }
        if (r != null && !r.name.equalsIgnoreCase(name)) {
            synchronized (records) {
                records.remove(r);
            }
            Bot old = bots.remove(player.getUUID());
            if (old != null) old.session.close();
            r = null;
        }
        boolean created = r == null;
        if (r == null) {
            r = new Record();
            r.owner = player.getUUID();
            r.name = name;
            r.uuid = UUID.nameUUIDFromBytes(("ClaudeCompanionBot:" + player.getUUID() + ":" + name.toLowerCase(Locale.ROOT)).getBytes(StandardCharsets.UTF_8));
            r.skin = Skins.isPlayerName(Config.botSkin) ? "claude" : Config.botSkin.toLowerCase(Locale.ROOT);
            synchronized (records) {
                records.add(r);
            }
        }
        r.ownerName = player.getGameProfile().name();
        r.active = true;
        save();
        boolean fresh = created && Skins.isPlayerName(Config.botSkin);
        placeInWorld(r, player, true);
        if (fresh) setSkin(player, r, Config.botSkin);
        Bot b = bots.get(player.getUUID());
        if (b != null) {
            info(player, r.name + " joined, playing in survival with model " + show(Config.botModel) + " and effort " + show(Config.botEffort) + ".");
            info(player, "Talk in normal chat" + " (when others are online, say their name). /claude goal <text> gives a goal, /claude bot help lists the rest.");
            b.session.doDono(r.ownerName + " just called you into the world. Say hi briefly in chat"
                    + (r.goalActive && !r.goal.isBlank() ? " and keep going with your goal." : " and follow them."));
        }
    }

    /** The goal is done: the one it was put in front of comes back by itself. Returns that one, empty when there is none. */
    String terminarObjetivo(Bot b, String resumo) {
        Record rec = b.rec;
        b.tasks.encerrarLista();
        rec.goalActive = false;
        String antes = rec.objetivoAnterior();
        if (!resumo.isBlank()) rec.notes = (rec.notes.isBlank() ? "" : rec.notes + " ") + "Finished goal: " + resumo;
        if (rec.notes.length() > 2000) rec.notes = rec.notes.substring(rec.notes.length() - 2000);
        b.tasks.objetivoDeVolta(antes);
        if (!antes.isEmpty()) {
            rec.goal = antes;
            rec.goalFala = null; // it was read when it was given
            rec.goalActive = true;
        }
        save();
        if (!antes.isEmpty() && !b.tasks.planoDoObjetivoVivo()) b.session.doDono("Back to the goal from before: " + antes);
        return antes;
    }

    private void goal(ServerPlayer player, Record r, Bot b, String text) {
        if (r == null || !r.active || b == null) {
            info(player, "Spawn a companion first with /claude spawn.");
            return;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            info(player, r.goal.isBlank() ? "No goal set. Use /claude goal <what to do>." : "Goal" + (r.goalActive ? "" : " (paused)") + ": " + r.goal);
            return;
        }
        if (lower.equals("clear") || lower.equals("none")) {
            r.goal = "";
            r.goalActive = false;
            String antes = r.objetivoAnterior();
            if (!antes.isEmpty()) {
                r.goal = antes;
                r.goalFala = null;
                r.goalActive = true;
                b.tasks.objetivoApagado();
                save();
                b.session.doDono("Goal taken back by " + r.ownerName + ". Back to the goal from before: " + antes);
                info(player, "Goal cleared. Back to the one before: " + antes + " (clear again to drop it too).");
                return;
            }
            b.tasks.novoObjetivo();
            b.setFollow(true);
            save();
            b.session.event(r.ownerName + " cleared your goal. Go back to following them and helping when asked.", false);
            info(player, "Goal cleared.");
            return;
        }
        // The paused goal given again in the same words is the same as resuming it.
        if (lower.equals("resume") || lower.equals("continue") || !r.goalActive && r.goal.equals(text)) {
            if (r.goal.isBlank()) {
                info(player, "There is no goal to resume.");
                return;
            }
            r.goalActive = true;
            b.tasks.resumeForGoal();
            save();
            b.session.doDono("Goal resumed by " + r.ownerName + ".");
            info(player, "Goal resumed: " + r.goal);
            return;
        }
        if (lower.equals("pause")) {
            r.goalActive = false;
            b.tasks.pauseForGoal();
            save();
            b.session.event("Goal paused by " + r.ownerName + ". Stop working on it until told otherwise.", false);
            info(player, "Goal paused.");
            return;
        }
        r.tirarDaPilha(text);
        if (r.goalActive && !r.goal.isBlank() && !r.goal.equals(text)) r.guardarObjetivo();
        r.goal = r.goalFala = text;
        r.goalActive = true;
        b.tasks.novoObjetivo();
        save();
        // Understood word for word: the mod gets it all by itself, without a turn of the AI.
        if (b.tasks.lerObjetivo(text, true)) b.session.event("New goal from " + r.ownerName + ": " + text + ". The organizer took it as a list of items and gets all of it by itself.", false);
        else b.session.doDono("New goal from " + r.ownerName + ": " + text);
        info(player, "Goal set: " + text);
    }

    private void bot(ServerPlayer player, Record r, Bot b, String text) {
        String[] raw = text.trim().split("\\s+");
        String[] parts = text.toLowerCase(Locale.ROOT).split("\\s+");
        String sub = parts[0];
        String arg = parts.length > 1 ? parts[1] : null;
        switch (sub) {
            case "model" -> {
                if (arg == null) {
                    info(player, "Bot model " + show(Config.botModel) + ". Use /claude bot model <" + String.join("|", SessionManager.MODELS) + ">.");
                    return;
                }
                String v = arg.equals("default") ? "" : arg;
                if (!v.isEmpty() && !v.matches("[a-z0-9.\\[\\]_-]+")) {
                    info(player, "Invalid model name.");
                    return;
                }
                Config.botModel = v;
                Config.save();
                info(player, "Bot model set to " + show(v) + ", used from its next turn.");
                return;
            }
            case "effort", "reasoning" -> {
                if (arg == null) {
                    info(player, "Bot effort " + show(Config.botEffort) + ". Use /claude bot effort <" + String.join("|", SessionManager.EFFORTS) + ">.");
                    return;
                }
                if (!SessionManager.EFFORTS.contains(arg)) {
                    info(player, "Effort options are " + String.join(", ", SessionManager.EFFORTS) + ".");
                    return;
                }
                Config.botEffort = arg.equals("default") ? "" : arg;
                Config.save();
                info(player, "Bot effort set to " + show(Config.botEffort) + ", used from its next turn.");
                return;
            }
            case "", "help" -> {
                help(player);
                return;
            }
            case "watch", "pov", "view", "spectate" -> {
                watch(player, r, raw.length > 1 ? raw[1] : null);
                return;
            }
            case "skin" -> {
                if (r == null) {
                    info(player, "Spawn a companion first with /claude spawn.");
                    return;
                }
                if (arg == null) {
                    info(player, r.name + " uses the " + (r.skin.equals("claude") || r.skin.equals("none") ? r.skin : r.skin + " player") + " skin. Use /claude bot skin <claude|none|player name>.");
                    return;
                }
                String v = raw.length > 1 ? raw[1] : arg;
                if (!v.equalsIgnoreCase("claude") && !v.equalsIgnoreCase("none") && !Skins.isPlayerName(v)) {
                    info(player, "Use claude, none, or a Minecraft player name (3 to 16 letters, digits or underscores).");
                    return;
                }
                setSkin(player, r, v);
                return;
            }
            default -> { }
        }
        if (r == null || !r.active || b == null) {
            info(player, "Spawn a companion first with /claude spawn.");
            return;
        }
        ServerPlayer p = b.player();
        switch (sub) {
            case "status" -> {
                info(player, b.statusLine().replaceAll("^\\[|\\]$", ""));
                info(player, "Goal: " + (r.goal.isBlank() ? "none" : r.goal + (r.goalActive ? "" : " (paused)")) + ". Brain: " + b.session.state()
                        + ", model " + show(Config.botModel) + ", effort " + show(Config.botEffort) + ".");
            }
            case "stop" -> {
                b.tasks.control(player.getUUID(), "pare");
                r.goalActive = false;
                save();
                info(player, r.name + " stopped. The goal is paused, /claude goal resume continues it.");
            }
            case "new", "reset" -> {
                b.session.cancel();
                sessions.saveSessionId(r.uuid, null);
                b.session.esquecerVisitas();
                info(player, r.name + " starts a fresh conversation. Notes and memory files are kept.");
            }
            case "follow" -> {
                b.tasks.control(player.getUUID(), "me segue");
                b.session.event(r.ownerName + " told you to follow them. You are walking behind them now.", false);
                info(player, r.name + " follows you, walking.");
            }
            case "idle" -> idleCommand(player, b, text.trim().replaceFirst("(?i)^idle\\s*", ""));
            case "stay" -> {
                b.tasks.control(player.getUUID(), "espera");
                b.session.event(r.ownerName + " told you to stay where you are.", false);
                info(player, r.name + " stays here.");
            }
            default -> help(player);
        }
    }

    /**
     * /claude bot watch [name|off]: the player sees through a companion's eyes in spectator mode. Without a name it is
     * their own companion; any allowed player may name another one.
     */
    private void watch(ServerPlayer player, Record own, String arg) {
        Watch.Saved now = watch.of(player.getUUID());
        if (arg != null && java.util.Set.of("off", "stop", "no", "false", "back").contains(arg.toLowerCase(Locale.ROOT))) {
            if (now == null) info(player, "You are not watching anyone.");
            else watch.stop(player, "Back to your own view.");
            return;
        }
        Record r = own;
        if (arg != null) {
            r = null;
            synchronized (records) {
                for (Record x : records) if (x.active && x.name.equalsIgnoreCase(arg)) r = x;
            }
            if (r == null) {
                info(player, "No companion called " + arg + " is in this world.");
                return;
            }
        }
        if (r == null || !r.active) {
            info(player, "Spawn a companion first with /claude spawn.");
            return;
        }
        if (now != null && now.bot.equals(r.uuid)) {
            watch.stop(player, "Back to your own view.");
            return;
        }
        ServerPlayer p = server.getPlayerList().getPlayer(r.uuid);
        if (p == null || !p.isAlive()) {
            info(player, r.name + " is not in the world right now, try again in a moment.");
            return;
        }
        if (player.isSleeping()) {
            info(player, "Wake up first.");
            return;
        }
        watch.start(player, p);
        info(player, "Watching through " + r.name + "'s eyes. Sneak or /claude bot watch off to come back where you were.");
        Bot b = byPlayer(r.uuid);
        if (b != null) b.session.event(player.getGameProfile().name() + " is now watching you play through your eyes (spectator camera, they see what you see). "
                + "Keep doing what you were doing.", false);
    }

    /** Changes the companion's skin and brings it back in so every client sees it. Player names are looked up at Mojang first. */
    private void setSkin(ServerPlayer player, Record r, String skin) {
        if (!Skins.isPlayerName(skin)) {
            r.skin = skin.toLowerCase(Locale.ROOT);
            r.skinValue = "";
            r.skinSignature = "";
            save();
            reloadSkin(r);
            info(player, r.name + " now uses the " + (r.skin.equals("none") ? "default" : "Claude") + " skin.");
            return;
        }
        info(player, "Looking up " + skin + "'s skin at Mojang...");
        UUID owner = player.getUUID();
        Thread t = new Thread(() -> {
            String[] got;
            String err;
            try {
                got = Skins.fetch(skin);
                err = null;
            } catch (Exception e) {
                got = null;
                err = e.getMessage();
            }
            String[] res = got;
            String why = err;
            server.execute(() -> {
                ServerPlayer o = server.getPlayerList().getPlayer(owner);
                if (res == null) {
                    if (o != null) o.sendSystemMessage(Msg.error("Could not get the skin of " + skin + ": " + why));
                    return;
                }
                r.skin = res[0];
                r.skinValue = res[1];
                r.skinSignature = res[2];
                save();
                reloadSkin(r);
                if (o != null) info(o, r.name + " now wears " + res[0] + "'s skin.");
            });
        }, "claudecompanion-skin");
        t.setDaemon(true);
        t.start();
    }

    /** Clients keep the skin from when the player joined, so the bot leaves and comes back in at the same spot. */
    private void reloadSkin(Record r) {
        ServerPlayer p = server.getPlayerList().getPlayer(r.uuid);
        ServerPlayer owner = server.getPlayerList().getPlayer(r.owner);
        if (p == null || owner == null || !r.active || p.isDeadOrDying()) return;
        Bot b = bots.get(r.owner);
        if (b != null) b.stopCurrent(p, "changing skin");
        removePlayer(p, "changing skin");
        placeInWorld(r, owner, false);
    }

    private void help(ServerPlayer player) {
        info(player, "/claude spawn [name] calls your companion, /claude despawn sends them away.");
        info(player, "Chat normally to talk to them. With other people online, start with their name or @bot.");
        info(player, "/claude goal <text> gives a goal (for example get every advancement), /claude goal pause|resume|clear.");
        info(player, "/claude bot model <sonnet|haiku|...> and /claude bot effort <low|medium|...> pick their brain.");
        info(player, "/claude bot skin <claude|none|player name> changes their skin.");
        info(player, "/claude bot status|stop|follow|stay|new, and /claude idle <seguir|ficar|casa|guarda> [raio N] for what they do with nothing to do.");
        info(player, "/claude bot watch shows the game through their eyes, sneak or /claude bot watch off to come back.");
    }

    private static void info(ServerPlayer p, String text) {
        p.sendSystemMessage(Msg.info(text));
    }

    static String show(String v) {
        return v == null || v.isBlank() ? "default" : v;
    }
}
