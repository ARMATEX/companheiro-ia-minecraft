package com.kxinha.claudecompanion.bot;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;

import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.vigia.Escada;
import com.kxinha.claudecompanion.vigia.HoraMundo;
import com.kxinha.claudecompanion.vigia.Quebras;
import com.kxinha.claudecompanion.vigia.Vigia;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;

/**
 * Notices what nobody else does, and only that. Whoever judges something already keeps it: the walk
 * (Travada), an action where nothing changes (Bot, Action.stalled), a repeated step (Planejador), its life (Cuidado). Here:
 * the time of the world, blocks that come back or give nothing, and a queue with work that does not start. Each becomes
 * another way, or a question; Vigia keeps the incidents, one for each target, for the log and the panel. Server thread.
 */
final class Olheiro {
    private static final int SEGUNDO = 20, CONFERE_QUEBRA = 40, DEGRAU = 1200, MEDIDAS = 6000, HISTORICO = 12;
    private static final long RECHECA_MS = 30_000, HORA_DE_NOVO_MS = 3_600_000;

    private final Bot b;
    private final Vigia vigia = new Vigia();
    private final Map<String, BooleanSupplier> resolvido = new HashMap<>();
    private final Deque<String> historico = new ArrayDeque<>();
    private final HoraMundo hora = new HoraMundo();
    private HoraMundo.Estado estadoHora = HoraMundo.Estado.AGUARDANDO;
    private long horaDita = -HORA_DE_NOVO_MS;
    private final Escada fila = new Escada(DEGRAU, 3);
    private final Quebras quebras = new Quebras();
    private long quebrasDe = -1;
    private int desligadoAte;
    private long nsSoma, nsMax;
    private int nsTicks;

    /** One broken block, looked at again two seconds later. */
    private record Quebra(BlockPos pos, BlockState era, ServerLevel onde, int tick, long tarefa, Map<String, Integer> mochila) {}

    private Quebra quebra;

    Olheiro(Bot b) {
        this.b = b;
    }

    private static long agora() {
        return System.nanoTime() / 1_000_000;
    }

    void tick(ServerPlayer p) {
        if (b.tickCount < desligadoAte) return;
        long t0 = System.nanoTime();
        try {
            if (quebra != null && b.tickCount - quebra.tick >= CONFERE_QUEBRA) conferirQuebra(p);
            if (b.tickCount % SEGUNDO == 11) {
                olharHora(p);
                olharFila(p);
                rechecar();
            }
        } catch (RuntimeException e) {
            // A defect here must not cost the bot its tick.
            ClaudeCompanion.LOG.warn("VIGIA_DESLIGADO por 5 min", e);
            desligadoAte = b.tickCount + 6000;
            quebra = null;
        }
        long ns = System.nanoTime() - t0;
        nsSoma += ns;
        nsMax = Math.max(nsMax, ns);
        if (++nsTicks < MEDIDAS) return;
        ClaudeCompanion.LOG.info("VIGIA_CUSTO media_us={} max_ms={} alarmes={}", String.format(Locale.ROOT, "%.1f", nsSoma / 1e3 / nsTicks), String.format(Locale.ROOT, "%.2f", nsMax / 1e6), vigia.alarmes());
        nsSoma = nsMax = nsTicks = 0;
    }

    // ---- Incidents

    private void incidente(String alvo, String sintoma, String prova, String faz, BooleanSupplier passou) {
        var r = vigia.registrarConfirmado(alvo, sintoma, agora(), prova, new Vigia.PlanoResolucao("passou", RECHECA_MS, faz, sintoma, List.of()));
        resolvido.put(alvo, passou);
        ClaudeCompanion.LOG.info("VIGIA_INCIDENTE id={} novo={} alvo={} sintoma={} prova={} faz={}", r.incidente().id(), r.alarmeNovo(), alvo, sintoma, prova, faz);
        lembrar(alvo + ": " + sintoma + "; " + faz);
    }

    private void lembrar(String linha) {
        historico.addLast(java.time.LocalTime.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + " " + linha);
        while (historico.size() > HISTORICO) historico.removeFirst();
    }

    private void rechecar() {
        for (var i : vigia.incidentes()) {
            var c = resolvido.get(i.alvo());
            if (vigia.rechecar(i.alvo(), agora(), c == null || c.getAsBoolean()).estado() != Vigia.EstadoIncidente.RESOLVIDO) continue;
            vigia.arquivarIncidente(i.alvo());
            resolvido.remove(i.alvo());
            ClaudeCompanion.LOG.info("VIGIA_RESOLVIDO id={} alvo={}", i.id(), i.alvo());
            lembrar(i.alvo() + ": resolvido");
        }
    }

    /** The last ones, oldest first, for the panel. */
    List<String> resumo() {
        return List.copyOf(historico);
    }

    /** Bot stopped an action in which nothing changed any more: noted with the others. */
    void parou(Action a, int segundos) {
        incidente(a.kind + (a.taskId > 0 ? " #" + a.taskId : ""), "nada mudou por " + segundos + " s", a.status, "parei e tento de outro jeito", () -> b.action != a);
    }

    // ---- The time of the world

    private void olharHora(ServerPlayer p) {
        var regras = b.server.overworld().getGameRules();
        var r = hora.observar(new HoraMundo.Sonda(agora(), b.server.getTickCount(), p.level().getOverworldClockTime(), regras.get(GameRules.ADVANCE_TIME), p.isSleeping(), false));
        if (r.sondagemNova() || r.estado() == HoraMundo.Estado.ESPERADO_PARADO) estadoHora = r.estado();
        if (!r.disparouAgora()) return;
        incidente("hora do mundo", "hora parada", "andou " + r.avancoHora() + " em " + r.avancoTicks() + " ticks", "sigo sem esperar amanhecer", () -> estadoHora != HoraMundo.Estado.HORA_PARADA && estadoHora != HoraMundo.Estado.SUSPEITA);
        b.session.event("The time of the world is not moving, although the rule for it is on: waiting for the morning does not help. Go on without it." + (p.isSleeping() ? " You are in bed and count as a player: something may be waiting for you." : ""), false);
        if (agora() - horaDita < HORA_DE_NOVO_MS) return;
        horaDita = agora();
        b.say(b.rec.ownerName + ", a hora do mundo está parada: esperar amanhecer não adianta. Sigo com o trabalho."
                + (p.isSleeping() ? " Estou na cama e conto como jogador; alguma coisa pode estar esperando por mim." : ""));
    }

    // ---- Work that does not start

    private void olharFila(ServerPlayer p) {
        var e = b.tasks.semComecar();
        String causa = e == null ? "" : e.causa();
        if (causa.startsWith("reflexo_")) {
            // A reflex is stuck only when nothing at all changes and there is nobody to be careful of.
            boolean perigo = !p.level().getEntitiesOfClass(Mob.class, p.getBoundingBox().inflate(16), m -> m.isAlive() && m instanceof Enemy).isEmpty();
            causa = perigo ? "" : causa + " " + p.blockPosition().asLong() + " " + Math.round(p.getHealth()) + " " + p.getFoodData().getFoodLevel() + " " + Inv.fingerprint(p);
        }
        int degrau = fila.observar(causa.isEmpty() ? "" : e.tarefa() + " " + causa, b.tickCount);
        if (degrau == 0) return;
        long id = e.tarefa();
        String faz = b.tasks.sacudir(id, degrau, e.causa());
        incidente("fila", "a tarefa #" + id + " não começa", e.causa() + " há " + degrau * DEGRAU / 20 + " s", faz, () -> !fila.parado());
    }

    // ---- Blocks that come back, or give nothing

    /** Mining broke this block (Body.Digger). One at a time is looked at: enough to notice, and cheap. */
    void quebrou(ServerPlayer p, BlockPos pos, BlockState era, long tarefa) {
        if (quebra != null || tarefa == 0 || b.tickCount < desligadoAte || era.getBlock() instanceof FallingBlock || !p.hasCorrectToolForDrops(era)) return;
        quebra = new Quebra(pos.immutable(), era, p.level(), b.tickCount, tarefa, Inv.summary(p));
    }

    private void conferirQuebra(ServerPlayer p) {
        Quebra q = quebra;
        quebra = null;
        if (q.onde != p.level() || !q.onde.isLoaded(q.pos) || b.tasks.colocadosDe(q.tarefa).contains(q.pos.asLong())) return;
        if (quebrasDe != q.tarefa) quebras.zerar();
        quebrasDe = q.tarefa;
        boolean voltou = q.onde.getBlockState(q.pos).is(q.era.getBlock());
        var tem = Inv.summary(p);
        boolean ganhou = tem.entrySet().stream().anyMatch(e -> e.getValue() > q.mochila.getOrDefault(e.getKey(), 0))
                || !q.onde.getEntitiesOfClass(ItemEntity.class, new net.minecraft.world.phys.AABB(q.pos).inflate(8).expandTowards(0, -40, 0)).isEmpty(); // from a tower or a ledge they fall far
        var a = quebras.conferir(voltou, ganhou, ganhou || RequisitosJogo.quaseSempreSolta(p, q.era));
        if (a == Quebras.Achado.NADA) return;
        String bloco = Inv.id(q.era.getBlock());
        boolean regra = a == Quebras.Achado.SEM_ITEM && !q.onde.getGameRules().get(GameRules.BLOCK_DROPS);
        Action m = b.action;
        boolean dela = m instanceof Actions.Mine && m.taskId == q.tarefa && !m.done();
        incidente("minerar #" + q.tarefa, a == Quebras.Achado.VOLTAM ? "o bloco volta depois de quebrado (lugar protegido?)" : regra ? "blocos não soltam itens neste mundo" : "não caiu nada", bloco + " em " + Actions.fmt(q.pos),
                !dela ? "a tarefa já tinha parado" : regra ? "pergunto ao dono" : "procuro em outro lugar", () -> true);
        if (!dela) return;
        m.cleanup(b, p);
        m.fail(a == Quebras.Achado.VOLTAM ? "the blocks I break near " + Actions.fmt(q.pos) + " come back, the place may be protected"
                : regra ? "blocks drop nothing in this world, the rule block_drops is off" : "I broke " + bloco + " near " + Actions.fmt(q.pos) + " and nothing dropped");
    }
}
