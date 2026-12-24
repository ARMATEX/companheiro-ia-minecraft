package com.kxinha.claudecompanion.bot;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.JsonObject;
import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.diario.DiarioAtividade;
import com.kxinha.claudecompanion.diario.LinhaChave;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Cola 26.1 do diario de atividade: abre o {@link DiarioAtividade} em {@code <mundo>/claudecompanion/logs}, recebe os
 * eventos do jogo (quebra, colocacao, mochila, fim de acao, tarefa, turno da IA) e liga a ponte que copia para o
 * diario as linhas "CHAVE k=v" que o mod ja escreve no log. Server thread, salvo {@link #ia}.
 */
final class Atividade {
    private Atividade() {}

    private static volatile DiarioAtividade diario;
    private static org.apache.logging.log4j.core.Appender ponte;

    /** Liga o diario se diarioAtividade=true (padrao); desligado, nem a pasta logs e criada. */
    static void abrir(MinecraftServer server) {
        fechar();
        if (!com.kxinha.claudecompanion.Config.diarioAtividade) return;
        Path dir = server.getWorldPath(LevelResource.ROOT).resolve("claudecompanion").resolve("logs");
        diario = new DiarioAtividade(dir);
        instalarPonte();
        // So o caminho relativo ao mundo: o absoluto tem o nome do usuario do PC.
        ev("MUNDO_ABERTO", "pasta", "claudecompanion/logs", "fala", com.kxinha.claudecompanion.Config.diarioChat);
    }

    /** Bot cujo tick esta rodando nesta thread: marca os eventos da ponte do log (so o server thread usa). */
    private static final ThreadLocal<String> BOT_DO_TICK = new ThreadLocal<>();

    static void noTick(Bot b) {
        BOT_DO_TICK.set(b == null ? null : b.name());
    }

    static void fechar() {
        DiarioAtividade d = diario;
        if (d == null) return;
        ev("MUNDO_FECHADO", "medidas", d.medidas(), "ponte", medidasPonte());
        String mp = medidasPonte();
        removerPonte();
        diario = null;
        d.close();
        ClaudeCompanion.LOG.info("DIARIO_FECHADO {}; ponte do log: {}", d.medidas(), mp);
    }

    static void flush() {
        DiarioAtividade d = diario;
        if (d != null) d.flush();
    }

    static DiarioAtividade diario() {
        return diario;
    }

    static void ev(String tipo, Object... kv) {
        DiarioAtividade d = diario;
        if (d != null) d.registrar(tipo, kv);
    }

    // Eventos diretos

    /** Um bloco quebrado. Escreve a linha QUEBRA de sempre (o probe le) e o evento com a posicao. */
    static void quebra(ServerPlayer p, BlockPos pos, String bloco, String ferramenta, boolean coletar, long tarefa, int ticks) {
        String motivo = coletar ? "coletar" : "passagem";
        ClaudeCompanion.LOG.info("QUEBRA bloco={} ferramenta={} motivo={} tarefa={} ticks={}", bloco, ferramenta, motivo, tarefa, ticks);
        ev("QUEBRA", "bot", nome(p), "bloco", bloco, "x", pos.getX(), "y", pos.getY(), "z", pos.getZ(), "dim", dim(p),
                "ferramenta", ferramenta, "motivo", motivo, "tarefa", tarefa, "ticks", ticks);
    }

    static void coloca(ServerPlayer p, BlockPos pos, String bloco) {
        // Motivo set by the caller (ponte | torre | pilar-reflexo); anything else is a tool or action placing (ferramenta).
        String motivo = Inv.colocaMotivo == null ? "ferramenta" : Inv.colocaMotivo;
        boolean reservado = Inv.colocaReservado;
        Inv.colocaMotivo = null;
        Inv.colocaReservado = false;
        ClaudeCompanion.LOG.info("COLOCA bloco={} motivo={} tarefa={}{}", bloco, motivo, Body.tarefaAtual, reservado ? " item_reservado" : "");
        ev("COLOCA", "bot", nome(p), "bloco", bloco, "x", pos.getX(), "y", pos.getY(), "z", pos.getZ(), "dim", dim(p), "tarefa", Body.tarefaAtual,
                "motivo", motivo, "item_reservado", reservado);
    }

    static void acaoFim(Bot b, Action a) {
        ev("ACAO", "bot", b.name(), "acao", a.kind, "fim", a.failed ? "falhou" : "ok", "resultado", curto(a.result(), 300),
                "tarefa", a.taskId, "ticks", a.ticks, "unidades", a.unidades());
    }

    /** Um turno da IA terminou. Thread da sessao. usage = o objeto "usage" do evento result do CLI (pode faltar). */
    static void ia(String bot, JsonObject usage, long ms, List<String> propostas, double custo, boolean erro) {
        long in = num(usage, "input_tokens"), out = num(usage, "output_tokens");
        long cache = num(usage, "cache_read_input_tokens") + num(usage, "cache_creation_input_tokens");
        ev("IA", "bot", bot, "tokens", in + out + cache, "entrada", in, "saida", out, "cache", cache, "duracaoMs", ms,
                "custo_usd", custo, "propos", List.copyOf(propostas), "erro", erro);
    }

    // Observacao por segundo (mochila e estados das tarefas)

    private static final class Obs {
        Map<String, Integer> mochila;
        final Map<Long, String> estados = new HashMap<>();
    }

    private static final Map<UUID, Obs> OBS = new ConcurrentHashMap<>();

    /** Uma vez por segundo, por bot. Server thread. */
    static void observar(Bot b, ServerPlayer p) {
        if (diario == null || p == null) return;
        Obs o = OBS.computeIfAbsent(b.id(), k -> new Obs());
        Map<String, Integer> agora = Inv.summary(p);
        if (o.mochila != null) {
            Map<String, Integer> d = new TreeMap<>(Task.delta(o.mochila, agora));
            if (!d.isEmpty()) {
                Task t = b.tasks.currentTask();
                Action a = b.action;
                ev("ITEM", "bot", b.name(), "delta", d, "tarefa", t == null ? 0 : t.id(), "acao", a == null ? "" : a.kind);
            }
        }
        o.mochila = agora;
        Map<Long, String> vistos = new HashMap<>();
        for (Task t : b.tasks.list()) {
            String chave = t.estado().name() + "|" + t.motivo();
            vistos.put(t.id(), chave);
            String antes = o.estados.get(t.id());
            if (chave.equals(antes)) continue;
            ev("TAREFA", "bot", b.name(), "id", t.id(), "tarefaTipo", t.tipo(), "args", t.argumentos().toString(),
                    "de", antes == null ? "" : estado(antes), "para", estado(chave), "motivo", t.motivo(),
                    "pedido", b.rec.owner.equals(t.solicitante()) ? b.rec.ownerName : t.solicitante().toString().substring(0, 8),
                    "autoridade", t.autoridade().name(), "prioridade", t.prioridade(), "feito", t.feitoTotal(), "pai", t.pai());
        }
        for (Long id : o.estados.keySet()) if (!vistos.containsKey(id)) ev("TAREFA", "bot", b.name(), "id", id, "de", estado(o.estados.get(id)), "para", "removida");
        o.estados.clear();
        o.estados.putAll(vistos);
    }

    static void esquecer(Bot b) {
        OBS.remove(b.id());
    }

    private static String estado(String chave) {
        return chave.substring(0, chave.indexOf('|')).toLowerCase(java.util.Locale.ROOT);
    }

    // Ponte do log (migracao): linhas "CHAVE k=v" do logger do mod viram eventos

    /**
     * Pendura um appender no LoggerConfig que JA governa o logger do mod (sem criar LoggerConfig novo, sem mudar a rota
     * do latest.log: Logger.addAppender criava um e as linhas do mod sumiam do latest.log, que o probe le).
     * <p>
     * ROOT: quando o mod nao tem LoggerConfig proprio (o normal), o que volta e o ROOT, e o appender passa a VER os
     * eventos INFO+ de todos os mods. O primeiro teste e o nome do logger (comparacao de String), entao o custo por
     * evento alheio e de dezenas de ns; medido em {@link #medidasPonte()} e escrito no DIARIO_FECHADO.
     */
    private static void instalarPonte() {
        try {
            String nome = ClaudeCompanion.LOG.getName();
            var ctx = (org.apache.logging.log4j.core.LoggerContext) org.apache.logging.log4j.LogManager.getContext(false);
            var lc = ctx.getConfiguration().getLoggerConfig(nome);
            pontePeloRoot = lc.getName().isEmpty();
            var ap = new org.apache.logging.log4j.core.appender.AbstractAppender("claudecompanion-diario", null, null, true,
                    org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY) {
                @Override
                public void append(org.apache.logging.log4j.core.LogEvent e) {
                    long t0 = System.nanoTime();
                    ponteVistos.increment();
                    try {
                        if (!nome.equals(e.getLoggerName())) return;
                        LinhaChave.Lida l = LinhaChave.ler(e.getMessage().getFormattedMessage(), com.kxinha.claudecompanion.Config.diarioChat);
                        if (l == null) return;
                        DiarioAtividade d = diario;
                        if (d == null) return;
                        var campos = new java.util.LinkedHashMap<String, Object>();
                        String bot = BOT_DO_TICK.get();
                        if (bot != null) campos.put("bot", bot);
                        campos.putAll(l.campos());
                        d.registrar(l.tipo(), campos);
                        ponteDoMod.increment();
                    } finally {
                        ponteNs.add(System.nanoTime() - t0);
                    }
                }
            };
            ap.start();
            lc.addAppender(ap, org.apache.logging.log4j.Level.INFO, null);
            ponte = ap;
            ponteEm = lc;
            ClaudeCompanion.LOG.info("DIARIO ponte do log no LoggerConfig {}", pontePeloRoot ? "ROOT (ve os eventos de todos os mods, filtra pelo nome)" : "'" + lc.getName() + "'");
        } catch (RuntimeException | LinkageError e) {
            // Outro backend de log: o diario so recebe os eventos diretos.
            ClaudeCompanion.LOG.warn("Diario: sem ponte do log ({})", e.toString());
        }
    }

    private static boolean pontePeloRoot;
    private static final java.util.concurrent.atomic.LongAdder ponteVistos = new java.util.concurrent.atomic.LongAdder(),
            ponteDoMod = new java.util.concurrent.atomic.LongAdder(), ponteNs = new java.util.concurrent.atomic.LongAdder();

    static String medidasPonte() {
        long v = ponteVistos.sum();
        return (pontePeloRoot ? "ROOT" : "proprio") + ", " + v + " eventos vistos, " + ponteDoMod.sum() + " do mod, custo medio "
                + (v == 0 ? 0 : ponteNs.sum() / v) + " ns por evento";
    }

    private static org.apache.logging.log4j.core.config.LoggerConfig ponteEm;

    private static void removerPonte() {
        if (ponte == null) return;
        try {
            if (ponteEm != null) ponteEm.removeAppender(ponte.getName());
            ponte.stop();
        } catch (RuntimeException | LinkageError ignored) {
        }
        ponte = null;
        ponteEm = null;
    }

    // Ajudas

    private static String nome(ServerPlayer p) {
        return p.getGameProfile().name();
    }

    private static String dim(ServerPlayer p) {
        return p.level().dimension().identifier().toString();
    }

    private static long num(JsonObject o, String k) {
        try {
            return o != null && o.has(k) ? o.get(k).getAsLong() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    static String curto(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
