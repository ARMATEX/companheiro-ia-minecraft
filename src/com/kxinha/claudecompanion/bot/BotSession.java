package com.kxinha.claudecompanion.bot;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.kxinha.claudecompanion.ClaudeCommand;
import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.ClaudeSession;
import com.kxinha.claudecompanion.Config;
import com.kxinha.claudecompanion.McpBridge;
import com.kxinha.claudecompanion.memoria.CotaIA;
import com.kxinha.claudecompanion.memoria.ModoSemIA;
import com.kxinha.claudecompanion.memoria.Pista;

import net.minecraft.server.level.ServerPlayer;

/**
 * The bot's own claude -p conversation. A turn starts when a player talks to the bot (chat turn) or,
 * while a goal is active, when the bot has nothing running or something important happened (auto turn).
 * There is no turn limit: the loop only rests while an action runs, while waiting for news, or after errors.
 */
final class BotSession {
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "claudecompanion-bot-timer");
        t.setDaemon(true);
        return t;
    });
    /** Tool names that make the bot do something in the world. An auto turn without any of them waits for news. */
    static final java.util.Set<String> ACTIONS = java.util.Set.of("go_to", "follow", "mine", "collect_items", "craft", "smelt", "get_items",
            "place_block", "break_block", "attack", "eat", "equip", "give", "use_item", "use_block", "use_entity", "container", "wait",
            "set_goal", "finish_goal", "jujutsu_use", "jujutsu_domain", "jujutsu_heal");
    /** Wait after a turn before asking again when the goal is active and the queue has nothing open. */
    private static final long FILA_VAZIA_MS = 20_000;
    /** Calls nobody asked for, and those of other players, per hour (Config.iaPorHora). */
    private final CotaIA cota;
    /** No call left for the owner's work: looks again then. A line of anybody does not wait for it. */
    private long semVagaAte;
    private static final long SEM_VAGA_MS = 60_000;
    private final ModoSemIA semIA = new ModoSemIA();

    /** The owner's work got on: going on with it is no idle call. */
    void progrediu() { cota.progrediu(); }

    private void aoDono(String texto) {
        if (texto.isEmpty()) return;
        bot.server.execute(() -> {
            ServerPlayer o = bot.owner();
            if (o != null) o.sendSystemMessage(net.minecraft.network.chat.Component.literal("[" + bot.name() + "] " + texto));
        });
    }

    /** May this turn call the AI? When not, what it was about waits (the owner's) or is dropped (somebody else's). Call with the lock. */
    private boolean temVaga(boolean fala, UUID quem, List<Evento> eventos) {
        long agora = System.currentTimeMillis();
        var motivo = fala ? CotaIA.Motivo.FALA : eventos.stream().anyMatch(e -> e.quem() != null) ? CotaIA.Motivo.CONTINUACAO : CotaIA.Motivo.PROPRIA;
        var r = cota.pedir(motivo, quem, Config.iaPorHora, agora);
        if (r.pode()) return true;
        ClaudeCompanion.LOG.info("IA_LIMITE motivo={} quem={} proprias={}", motivo, quem, cota.usadas(agora));
        aoDono(r.aviso());
        if (SolicitanteTurno.visita(bot.rec.owner, quem)) {
            if (fala) bot.semVaga();
            return false;
        }
        events.addAll(0, eventos);
        importantPending = events.stream().anyMatch(Evento::importante);
        urgentPending = events.stream().anyMatch(Evento::urgente);
        semVagaAte = agora + SEM_VAGA_MS;
        return false;
    }

    private final Bot bot;
    private final Object lock = new Object();
    private record Incoming(UUID requester, long revision, String line, String texto) {}
    private final List<Incoming> inbox = new ArrayList<>();
    /** quem: who asked for the work it came from, null when nobody did. comando: the owner did it himself, by command. */
    private record Evento(String texto, UUID quem, boolean urgente, boolean importante, boolean comando) {}
    private final List<Evento> events = new ArrayList<>();
    private boolean importantPending;
    private boolean urgentPending;
    private boolean needNews;
    private long lastTurnEnd;
    private long backoffUntil;
    private int fastFails;
    private final Thread worker;

    private volatile Process process;
    private volatile boolean closed;
    private volatile boolean cancelled;
    private volatile long turnStart;
    private volatile boolean inTurn;
    private volatile long turnRevision;
    private volatile UUID turnRequester;
    private volatile boolean handedOff;
    /** The organizer already refused one task of this turn for helping no requirement. */
    volatile boolean avisado;

    /** The owner spoke in this turn: the owner's order is absolute, the organizer only adds its warning. */
    boolean turnoDoDono() {
        return inTurn && (heardChat && bot.rec.owner.equals(turnRequester));
    }
    /** The running turn (or the last one) is a talk with somebody else than the owner. */
    private boolean turnoDeVisita() { return SolicitanteTurno.visita(bot.rec.owner, turnRequester); }

    /** Conversation of each other player. In memory only: it starts again with the world, and never becomes the owner's. */
    private final Map<UUID, String> visitas = new java.util.concurrent.ConcurrentHashMap<>();

    /** Conversations up to this version had everybody's lines in one: the first turn starts the owner's again. */
    private String conversa(UUID solicitante) {
        if (SolicitanteTurno.visita(bot.rec.owner, solicitante)) return visitas.get(solicitante);
        var s = bot.manager.sessions();
        UUID separada = UUID.nameUUIDFromBytes(("conversa separada " + bot.id()).getBytes(StandardCharsets.UTF_8));
        if (s.sessionId(separada) == null) {
            s.saveSessionId(bot.id(), null);
            s.saveSessionId(separada, "sim");
        }
        return s.sessionId(bot.id());
    }

    private void guardarConversa(UUID solicitante, String sid) {
        if (!SolicitanteTurno.visita(bot.rec.owner, solicitante)) bot.manager.sessions().saveSessionId(bot.id(), sid);
        else if (sid == null) visitas.remove(solicitante);
        else visitas.put(solicitante, sid);
    }

    void esquecerVisitas() { visitas.clear(); }

    /** What is said in a talk with somebody else than the owner goes out without this computer's folders, user name and e-mail. */
    String paraQuem(UUID solicitante, String texto) {
        return SolicitanteTurno.visita(bot.rec.owner, solicitante) ? Pista.semDadosDoPc(texto, System.getProperty("user.name"), bot.rec.ownerName) : texto;
    }

    /** At the last look, the owner's work had something for the AI. */
    private boolean trabalho;

    /** The turn was opened by a line of the owner (not by a goal, an event or another player). */
    private volatile boolean falaDoDono;
    boolean falaDoDono() { return inTurn && falaDoDono; }

    /** Same, or by something he did by command ("troca"): what comes of it is not the AI's own idea. */
    private volatile boolean comandoDoDono;
    boolean ordemDoDono() { return inTurn && (falaDoDono || comandoDoDono); }

    /** Every line of the owner this turn answers, as he wrote them: a "but without..." may be in the second one. */
    private volatile String textoDoDono = "";
    String textoDoDono() { return falaDoDono() ? textoDoDono : ""; }

    /** What went wrong in the last turn, empty when nothing did. */
    private volatile String erroDoTurno = "";
    String erroDoTurno() { return erroDoTurno; }

    /** No turn running and nothing that would open one right now. */
    boolean quieta() { return (!inTurn || turnoDeVisita()) && !hasUrgent(); }

    /** A player message reached the model during this turn. */
    private volatile boolean heardChat;
    /** The model used the chat tool during this turn. */
    volatile boolean spoke;

    BotSession(Bot bot) {
        this.bot = bot;
        cota = new CotaIA(bot.rec.owner);
        worker = new Thread(this::loop, "claudecompanion-bot");
        worker.setDaemon(true);
        worker.start();
    }

    // Input

    void chat(UUID requester, String from, String text, long revision) {
        boolean visita = SolicitanteTurno.visita(bot.rec.owner, requester);
        synchronized (lock) {
            inbox.add(new Incoming(requester, revision, visita ? Pista.fala(from, text) : "<" + from + "> " + text, text));
            if (!visita) aoDono(semIA.falaLivre(System.currentTimeMillis()));
            if (!visita) needNews = false; // somebody else talking is no reason to go back to the owner's goal earlier
            lock.notifyAll();
        }
    }

    /** The action is now owned by the queue; end this model turn promptly. */
    void handedOff(long revision) {
        if (!inTurn || turnRevision != revision) return;
        handedOff = true;
        TIMER.schedule(() -> {
            Process p = process;
            if (inTurn && handedOff && turnRevision == revision && p != null && p.isAlive()) ClaudeSession.kill(p);
        }, 2, TimeUnit.SECONDS);
    }

    boolean hasHandedOff(long revision) { return handedOff && turnRevision == revision; }

    /** Something that happened. Important events wake the bot while it has an active goal. */
    void event(String text, boolean important) {
        event(text, important, null);
    }

    void event(String text, boolean important, UUID quem) {
        synchronized (lock) {
            events.add(new Evento(text, quem, false, important, false));
            if (events.size() > 40) events.remove(0);
            if (important) {
                importantPending = true;
                needNews = false;
            }
            lock.notifyAll();
        }
    }

    /** What the owner did by command (a goal, calling it into the world): asked for, like a line of his. */
    void doDono(String text) {
        cota.progrediu();
        urgent(text, bot.rec.owner, true);
    }

    /** Always wakes the bot, goal or not. */
    void urgent(String text) {
        urgent(text, null);
    }

    /** Same, for something that follows from what "quem" asked: the turn it wakes acts on their behalf. */
    void urgent(String text, UUID quem) {
        urgent(text, quem, false);
    }

    /** A short order somebody said ("troca"), put in words for the AI: the owner's does not wait for the recovery. */
    void palavra(String text, UUID quem) {
        urgent(text, quem, bot.rec.owner.equals(quem));
    }

    private void urgent(String text, UUID quem, boolean comando) {
        synchronized (lock) {
            events.add(new Evento(text, quem, true, false, comando));
            urgentPending = true;
            needNews = false;
            lock.notifyAll();
        }
    }

    /** Takes the pending events this requester may act on; the others stay for a turn of their own. Call with the lock. */
    private List<Evento> tomarEventos(UUID solicitante) {
        List<Evento> tomados = new ArrayList<>();
        for (Evento e : events) if (SolicitanteTurno.entra(bot.rec.owner, e.quem(), solicitante)) tomados.add(e);
        events.removeAll(tomados);
        importantPending = events.stream().anyMatch(Evento::importante);
        urgentPending = events.stream().anyMatch(Evento::urgente);
        return tomados;
    }

    /** Takes the lines of this person out of the inbox; the others wait for a turn of their own. Call with the lock. */
    private List<Incoming> tomarFalas(UUID quem) {
        List<Incoming> l = new ArrayList<>(inbox.stream().filter(m -> m.requester().equals(quem)).toList());
        inbox.removeAll(l);
        return l;
    }

    /** News for the owner's work. What others say does not cut a wait short. */
    boolean hasUrgent() {
        synchronized (lock) {
            return urgentPending || inbox.stream().anyMatch(m -> m.requester().equals(bot.rec.owner));
        }
    }

    /**
     * New messages and events for a tool result in the middle of a turn, of the person the call acts for and nobody else.
     * A late call of an earlier turn gets nothing. Empty when there is nothing new.
     */
    String drainNews(long revision, UUID requester) {
        synchronized (lock) {
            if (!inTurn || revision != turnRevision || !java.util.Objects.equals(requester, turnRequester) || !bot.tasks.isCurrent(turnRevision)) return "";
            List<Evento> novos = tomarEventos(requester);
            List<Incoming> falas = tomarFalas(requester);
            if (falas.isEmpty() && novos.isEmpty()) return "";
            StringBuilder b = new StringBuilder();
            if (!falas.isEmpty()) {
                heardChat = true;
                b.append("\n\nNew chat messages (answer them with the chat tool):");
                for (Incoming m : falas) b.append("\n").append(m.line());
            }
            if (!novos.isEmpty()) {
                b.append("\n\nNew events:");
                for (Evento e : novos) b.append("\n").append(e.texto());
            }
            return b.toString();
        }
    }

    void cancel() {
        cancelled = true;
        synchronized (lock) {
            inbox.clear();
            events.clear();
            importantPending = false;
            urgentPending = false;
        }
        Process p = process;
        if (p != null) {
            ClaudeSession.kill(p);
        }
    }

    /** The owner took somebody's permission back: their lines, their conversation and the turn that is answering them end here. */
    void esquecer(UUID quem) {
        Process p = null;
        synchronized (lock) {
            inbox.removeIf(m -> m.requester().equals(quem));
            events.removeIf(e -> quem.equals(e.quem()));
            importantPending = events.stream().anyMatch(Evento::importante);
            urgentPending = events.stream().anyMatch(Evento::urgente);
            if (inTurn && quem.equals(turnRequester)) {
                cancelled = true;
                p = process;
            }
        }
        visitas.remove(quem);
        if (p != null) ClaudeSession.kill(p);
    }

    void close() {
        closed = true;
        cancel();
        worker.interrupt();
    }

    /** Start time of the running turn, or 0 when no turn runs. */
    long turnStartedAt() {
        return inTurn ? turnStart : 0;
    }

    String state() {
        if (inTurn) return "thinking for " + (System.currentTimeMillis() - turnStart) / 1000 + "s";
        long now = System.currentTimeMillis();
        if (backoffUntil > now) return "resting " + (backoffUntil - now) / 1000 + "s after errors";
        if (!bot.idle()) return "waiting for its action to finish";
        return "idle";
    }

    // Loop

    private boolean ready() {
        if (!bot.online) return false;
        long now = System.currentTimeMillis();
        if (now < backoffUntil) return false;
        boolean vaga = now >= semVagaAte;
        if (inbox.stream().anyMatch(m -> m.requester().equals(bot.rec.owner))) return trabalho = true;
        // It died, hides or makes its kit: everything but the owner's word waits, nothing is lost.
        if (bot.recompondo) return vaga && events.stream().anyMatch(Evento::comando) && (trabalho = true);
        if (vaga && urgentPending) return trabalho = true;
        if (!inbox.isEmpty() && !turnoDeVisita()) {
            trabalho = false; // their turn now, the owner's work the next one: no need to look (it would use up a call of the hour)
            return true;
        }
        return (trabalho = vaga && trabalhoDoDono(now)) || !inbox.isEmpty();
    }

    private boolean trabalhoDoDono(long now) {
        if (bot.tasks.paused() || bot.tasks.hasControl()) return false;
        BotManager.Record r = bot.rec;
        if (!r.goalActive || r.goal.isBlank()) return false;
        if (importantPending) return true;
        // The queue's work is the queue's to move, also between two steps or by a furnace, and a doubt is the
        // owner's: the mod tries again now and then. Work that does not start is seen by Olheiro, which calls the AI if need be.
        if (bot.tasks.vez() != TaskQueue.Vez.IA || !bot.idle()) return false;
        if (!needNews) return true;
        // Goal active, nothing open in the queue and the body idle: ask the model again soon (10 min standing
        // still after a chat-only turn).
        if (now - lastTurnEnd <= FILA_VAZIA_MS) return false;
        ClaudeCompanion.LOG.info("TURNO_FILA_VAZIA objetivo ativo, nada aberto na fila ({} nesta hora)", cota.usadas(now));
        return true;
    }

    private void loop() {
        while (!closed) {
            synchronized (lock) {
                try {
                    while (!closed && !ready()) lock.wait(1000);
                } catch (InterruptedException e) {
                    return;
                }
            }
            if (closed) return;
            try {
                turn(true);
            } catch (Exception e) {
                if (cancelled || closed) {
                    ClaudeCompanion.LOG.debug("Bot turn cancelled", e);
                } else {
                    ClaudeCompanion.LOG.error("Claude Companion bot turn failed", e);
                    if (!turnoDeVisita()) failed("Failed: " + e.getMessage());
                }
            } finally {
                process = null;
                inTurn = false;
                if (!turnoDeVisita()) lastTurnEnd = System.currentTimeMillis();
            }
        }
    }

    private void turn(boolean allowRetry) throws Exception {
        String claude = ClaudeSession.findClaude();
        if (claude == null) {
            // Without the wait, a pending message makes the loop retry nonstop and fill the log.
            backoffUntil = System.currentTimeMillis() + 60_000;
            failed("Could not find the claude executable. Set claudeCommand in config/claudecompanion.properties.");
            return;
        }
        boolean chatTurn;
        List<Incoming> chatMessages;
        String messages;
        List<Evento> eventos;
        // One person per turn: their lines, their events, their conversation, their authority. The rest waits for its own turn.
        Incoming lastChat = null;
        synchronized (lock) {
            chatMessages = tomarFalas(SolicitanteTurno.proximo(bot.rec.owner, inbox.stream().map(Incoming::requester).toList(), trabalho, turnoDeVisita()));
            chatTurn = !chatMessages.isEmpty();
            messages = chatMessages.stream().map(Incoming::line).collect(java.util.stream.Collectors.joining("\n"));
            if (chatTurn) lastChat = chatMessages.get(chatMessages.size() - 1);
            UUID outro = chatTurn ? null : SolicitanteTurno.soDeOutro(bot.rec.owner, events.stream().filter(Evento::urgente).map(Evento::quem).toList());
            turnRequester = outro != null ? outro : SolicitanteTurno.de(bot.rec.owner, lastChat == null ? null : lastChat.requester(), bot.rec.goalActive,
                    events.stream().map(Evento::quem).toList());
            eventos = tomarEventos(turnRequester);
            if (allowRetry && !temVaga(chatTurn, turnRequester, eventos)) return;
        }
        UUID solicitante = turnRequester;
        boolean visita = turnoDeVisita();
        String news = eventos.stream().map(Evento::texto).collect(java.util.stream.Collectors.joining("\n"));
        if (!visita) erroDoTurno = "";
        heardChat = chatTurn;
        textoDoDono = chatMessages.stream().filter(m -> bot.rec.owner.equals(m.requester())).map(m -> BotManager.stripLeadingMention(m.texto(), bot.name()))
                .collect(java.util.stream.Collectors.joining(" "));
        falaDoDono = lastChat != null && bot.rec.owner.equals(lastChat.requester());
        comandoDoDono = !visita && eventos.stream().anyMatch(Evento::comando);
        spoke = false;
        cancelled = false;
        handedOff = false;
        avisado = false;
        turnRevision = lastChat == null || visita ? bot.tasks.revision() : lastChat.revision();
        inTurn = true;
        turnStart = System.currentTimeMillis();

        Path workDir = workingDir();
        String sid = conversa(solicitante);
        boolean resume = sid != null;
        if (!resume) sid = UUID.randomUUID().toString();

        McpBridge bridge = bot.manager.sessions().bridge();
        String key = UUID.randomUUID().toString().replace("-", "");
        bridge.bindBot(key, bot.id(), turnRevision, solicitante, visita);

        ClaudeCommand cmd = visita
                ? ClaudeCommand.visita(claude, resume, sid, bridge.mcpConfig(key), Config.botModel, Config.botEffort, BotPrompt.visita(bot, solicitante))
                : ClaudeCommand.build(claude, resume, sid, bridge.mcpConfig(key), workDir,
                        Config.botAllowWeb, Config.botModel, Config.botEffort, BotPrompt.system(bot));

        String prompt = visita ? promptVisita(solicitante, messages, news) : prompt(chatTurn, messages, news);
        ProcessBuilder pb = new ProcessBuilder(cmd.args()).directory(workDir.toFile());
        Map<String, String> env = pb.environment();
        env.remove("LD_PRELOAD");
        env.remove("LD_LIBRARY_PATH");
        env.remove("CLAUDECODE");
        env.put("CLAUDE_COMPANION", "bot");

        Process p = pb.start();
        process = p;
        if (cancelled) ClaudeSession.kill(p);
        StringBuilder stderr = new StringBuilder();
        Thread errReader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = r.readLine()) != null) {
                    synchronized (stderr) {
                        stderr.append(l).append('\n');
                        if (stderr.length() > 4000) stderr.delete(0, stderr.length() - 4000);
                    }
                }
            } catch (IOException ignored) {
            }
        }, "claudecompanion-bot-stderr");
        errReader.setDaemon(true);
        errReader.start();
        try (OutputStream os = p.getOutputStream()) {
            os.write(prompt.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }

        int timeout = Config.botTurnTimeoutSeconds;
        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledFuture<?> watchdog = TIMER.schedule(() -> {
            timedOut.set(true);
            ClaudeSession.kill(p);
        }, timeout, TimeUnit.SECONDS);

        boolean gotResult = false;
        String pendingError = null;
        String finalText = "";
        int actionTools = 0;
        java.util.List<String> propostas = new java.util.ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                JsonObject ev;
                try {
                    JsonElement el = JsonParser.parseString(line);
                    if (!el.isJsonObject()) continue;
                    ev = el.getAsJsonObject();
                } catch (RuntimeException e) {
                    continue;
                }
                String type = s(ev, "type");
                if ("assistant".equals(type) && ev.has("message")) {
                    if (ev.has("parent_tool_use_id") && !ev.get("parent_tool_use_id").isJsonNull()) continue;
                    JsonObject msg = ev.getAsJsonObject("message");
                    if (!msg.has("content") || !msg.get("content").isJsonArray()) continue;
                    for (JsonElement c : msg.getAsJsonArray("content")) {
                        if (!c.isJsonObject()) continue;
                        JsonObject co = c.getAsJsonObject();
                        if ("tool_use".equals(s(co, "type"))) {
                            String name = s(co, "name").replaceFirst("^mcp__minecraft__", "");
                            if (ACTIONS.contains(name)) actionTools++;
                            if (propostas.size() < 20) propostas.add(name);
                            ClaudeCompanion.LOG.debug("[{}] tool {} {}", bot.name(), name, co.get("input"));
                        }
                    }
                } else if ("result".equals(type)) {
                    gotResult = true;
                    boolean isError = ev.has("is_error") && ev.get("is_error").getAsBoolean();
                    Atividade.ia(bot.name(), ev.has("usage") && ev.get("usage").isJsonObject() ? ev.getAsJsonObject("usage") : null,
                            System.currentTimeMillis() - turnStart, propostas,
                            ev.has("total_cost_usd") ? ev.get("total_cost_usd").getAsDouble() : 0, isError);
                    if (!isError) {
                        String newSid = s(ev, "session_id");
                        guardarConversa(solicitante, newSid.isEmpty() ? sid : newSid);
                        finalText = s(ev, "result");
                    } else {
                        String res = s(ev, "result");
                        pendingError = res.isEmpty() ? s(ev, "subtype") : res;
                    }
                }
            }
        } finally {
            watchdog.cancel(false);
            p.waitFor(5, TimeUnit.SECONDS);
            errReader.join(2000);
            bridge.unbind(key);
            cmd.cleanup();
        }

        String err;
        synchronized (stderr) {
            err = stderr.toString();
        }
        long took = System.currentTimeMillis() - turnStart;
        if (resume && allowRetry && err.contains("No conversation found")) {
            guardarConversa(solicitante, null);
            synchronized (lock) {
                if (!chatMessages.isEmpty()) inbox.addAll(0, chatMessages);
                events.addAll(0, eventos);
                importantPending = events.stream().anyMatch(Evento::importante);
                urgentPending = events.stream().anyMatch(Evento::urgente);
                trabalho = !visita;
            }
            turn(false);
            return;
        }
        if (cancelled) return;
        if (!bot.tasks.isCurrent(turnRevision)) return;
        if (handedOff) {
            fastFails = 0;
            aoDono(semIA.funcionou());
            // Killed on purpose after the hand-off, before any result event: keep the conversation for the next turn.
            if (!gotResult) guardarConversa(solicitante, sid);
            if (gotResult && (chatTurn || heardChat) && !spoke && !finalText.isBlank()) bot.say(paraQuem(solicitante, finalText));
            return;
        }
        if (timedOut.get()) {
            if (visita) ClaudeCompanion.LOG.warn("[{}] turno de visita passou de {}s", bot.name(), timeout);
            else failed("My turn took longer than " + timeout + "s and was cancelled.");
            return;
        }
        if (pendingError != null || !gotResult) {
            String why = pendingError != null ? pendingError : err.isBlank() ? "exit code " + p.exitValue() : lastLine(err);
            if (visita) {
                ClaudeCompanion.LOG.warn("[{}] turno de visita: {}", bot.name(), why); // not an error of the owner's order, and no pause for them
                return;
            }
            if (took < 30_000) {
                fastFails++;
                backoffUntil = System.currentTimeMillis() + Math.min(300_000L, 5_000L << Math.min(fastFails, 6));
            }
            failed("Claude error: " + why);
            return;
        }
        fastFails = 0;
        aoDono(semIA.funcionou());
        if ((chatTurn || heardChat) && !spoke && !finalText.isBlank()) bot.say(paraQuem(solicitante, finalText));
        if (!chatTurn && !heardChat && actionTools == 0) {
            synchronized (lock) {
                if (inbox.isEmpty() && !importantPending && !urgentPending) needNews = true;
            }
        }
        ClaudeCompanion.LOG.debug("[{}] turn done in {}s, {} action tools", bot.name(), took / 1000, actionTools);
    }

    /** Nothing of the owner in it: no goal, notes, places, deaths or tasks. */
    private String promptVisita(UUID quem, String messages, String news) {
        String s = "";
        if (bot.acesso.podePedir(quem)) try {
            s = bot.server.submit(bot::inventoryLine).get(5, TimeUnit.SECONDS) + "\n\n";
        } catch (Exception e) {
            s = "";
        }
        if (!messages.isEmpty()) s += "Chat messages:\n" + messages;
        if (!news.isEmpty()) s += "\n\nEvents:\n" + news;
        return s + "\n\nAnswer the chat. Your final text is said in public chat unless you used the chat tool.";
    }

    private String prompt(boolean chatTurn, String messages, String news) {
        String status;
        try {
            status = bot.server.submit(() -> bot.statusLine() + bot.inventoryLine() + "\n" + bot.tasks.summary()).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            status = "[status unavailable]";
        }
        BotManager.Record r = bot.rec;
        StringBuilder b = new StringBuilder(status);
        if (!r.goal.isBlank()) b.append("\n[Goal").append(r.goalActive ? "" : ", paused").append(": ").append(r.goal).append(']');
        else b.append("\n[No goal right now. Stay with ").append(r.ownerName).append(", chat, and help when asked.]");
        if (!r.notes.isBlank()) b.append("\n[Your notes: ").append(r.notes).append(']');
        List<String> deaths;
        synchronized (r) {
            deaths = r.deaths == null || Config.botDeathMemory <= 0 ? List.of()
                    : new ArrayList<>(r.deaths.subList(Math.max(0, r.deaths.size() - Config.botDeathMemory), r.deaths.size()));
        }
        if (!deaths.isEmpty()) {
            b.append("\n[Your recent deaths, oldest first. Learn from them and do not repeat the mistake: ");
            for (int i = 0; i < deaths.size(); i++) b.append(i == 0 ? "" : "; ").append(i + 1).append(") ").append(deaths.get(i));
            b.append(']');
        }
        if (!messages.isEmpty()) b.append("\n\nChat messages:\n").append(messages);
        if (!news.isEmpty()) b.append("\n\nEvents:\n").append(news);
        b.append("\n\n");
        if (chatTurn) {
            b.append("Answer the chat. If action is needed, hand one concrete action to the organizer, then end this turn. Your final text is said in public chat unless you used the chat tool.");
        } else if (bot.tasks.soOrdem()) {
            b.append(r.ownerName).append(" had stopped you or asked you to follow, and then gave one new order. Hand over the next action only if that order is not finished yet. "
                    + "Do not work on the goal or on older tasks. If the order is done, do nothing and end the turn, the mod takes you back to that by itself. "
                    + "Your final text here is private, use the chat tool to talk.");
        } else if (r.goalActive && !r.goal.isBlank()) {
            b.append("Keep working toward your goal. Your status and inventory are above, so hand one concrete next action to the organizer, then end this turn. "
                    + "Update your notes when you finish a milestone. Your final text here is private, use the chat tool to talk.");
        } else {
            b.append("If what ").append(r.ownerName).append(" asked for is not finished yet, hand its next step to the organizer. If it is finished, say so in one short line or say nothing, and end the turn: "
                    + "with no goal you do not start work nobody asked for (no extra tools, weapons, food or gathering unless the request needs it). "
                    + "Otherwise react to the events if needed. Your final text here is private, use the chat tool to talk.");
        }
        return b.toString();
    }

    /** The raw error goes to the log only: it may have a folder or a key in it. */
    private void failed(String text) {
        erroDoTurno = "a IA não respondeu";
        ClaudeCompanion.LOG.warn("[{}] {}", bot.name(), text);
        aoDono(semIA.falhou(ModoSemIA.classificar(text), System.currentTimeMillis()));
    }

    static Path workingDir() {
        String w = Config.botWorkingDir;
        Path p;
        if (w.isBlank()) {
            Path cfg = ClaudeCompanion.platform().configDir().toAbsolutePath();
            Path game = cfg.getParent() != null ? cfg.getParent() : Path.of("").toAbsolutePath();
            p = game.resolve("claudecompanion").resolve("bot");
        } else {
            p = Path.of(w.replaceFirst("^~", System.getProperty("user.home")));
        }
        try {
            Files.createDirectories(p);
        } catch (IOException e) {
            ClaudeCompanion.LOG.warn("Could not create {}", p, e);
        }
        return p;
    }

    private static String s(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private static String lastLine(String s) {
        String[] lines = s.strip().split("\n");
        return lines[lines.length - 1].strip();
    }
}
