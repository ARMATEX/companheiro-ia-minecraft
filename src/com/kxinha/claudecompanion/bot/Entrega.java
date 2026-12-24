package com.kxinha.claudecompanion.bot;

import java.util.function.Predicate;

import com.kxinha.claudecompanion.ClaudeCompanion;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/**
 * "Deliver N items to the chest at x y z": smelts what is missing (also a batch already in a furnace), walks to the
 * chest, writes a receipt to the world data, moves the items and confirms by the numbers. A receipt left by a crash
 * is checked first, so a delivery is never repeated blindly.
 */
final class Entrega extends Action {
    /** Test hook (delivery): stop between moving the items and confirming. */
    static volatile boolean pararAposTransferir;
    /** Test hook: stop after writing the receipt, before moving the items. */
    static volatile boolean pararAntesDeTransferir;

    private final String item;
    private final Predicate<ItemStack> isItem;
    private final int total;
    private final BlockPos bau;
    private final String fonte;
    private final Predicate<ItemStack> isFonte;
    private int entregue;
    private Action inner;
    private int phase;
    private boolean toldStop;
    /** Dimension of the chest ("minecraft:overworld"); a receipt is only checked there, at the chest. */
    private final String dim;
    private boolean conferirAoChegar;
    private int movidos;

    Entrega(String item, int total, BlockPos bau, String fonte, String dim) {
        super("entregar");
        this.item = item;
        this.isItem = s -> !s.isEmpty() && Inv.id(s.getItem()).equals(item);
        this.total = total;
        this.bau = bau;
        this.fonte = fonte;
        this.isFonte = fonte == null || fonte.isBlank() ? null : s -> !s.isEmpty() && Inv.id(s.getItem()).equals(fonte);
        this.dim = dim == null || dim.isBlank() ? "minecraft:overworld" : dim;
    }

    private net.minecraft.server.level.ServerLevel nivel(Bot b) {
        return b.lugares.nivel(dim);
    }

    /** At the chest, in the chest's dimension: the only place a receipt is checked. */
    private boolean noLugar(Bot b, ServerPlayer p) {
        return p.level() == nivel(b) && Posto.usa(p, bau);
    }

    private String outraDimensao(ServerPlayer p) {
        return "the chest is in " + dim + " and I am in " + p.level().dimension().identifier()
                + ": I do not check a delivery from far away, I need to go back there first";
    }

    @Override
    public int unidades() {
        return entregue;
    }

    @Override
    boolean watched() {
        return false;
    }

    @Override
    void resumed() {
        super.resumed();
        if (inner != null) inner.resumed();
        if (phase == 2) phase = 1;
    }

    @Override
    void cleanup(Bot b, ServerPlayer p) {
        if (inner != null) inner.cleanup(b, p);
        super.cleanup(b, p);
    }

    /** Items in the chest, read in the chest's own dimension; -1 when it is not loaded or not there (never evaluated). */
    private int noBau(Bot b) {
        return b.lugares.contarNoBau(dim, bau.getX(), bau.getY(), bau.getZ(), item);
    }

    @Override
    void tick(Bot b, ServerPlayer p) {
        status = entregue + "/" + total + " " + item.replace("minecraft:", "") + " delivered";
        if (inner != null) {
            inner.ticks++;
            inner.tick(b, p);
            if (!inner.done()) return;
            Action i = inner;
            inner = null;
            if (i.failed) {
                fail(i.result());
                return;
            }
        }
        switch (phase) {
            case 0 -> {
                // A receipt from before a pause, a reload or a crash: what do the chest and the backpack say?
                Recibo r = b.tasks.recibo(taskId);
                phase = 1;
                if (r == null) return;
                if (p.level() != nivel(b)) {
                    aguardando = true;
                    fail(outraDimensao(p));
                    return;
                }
                if (!noLugar(b, p)) {
                    // Far from the chest (reopened elsewhere): walk there first, then check.
                    conferirAoChegar = true;
                    phase = 2;
                    return;
                }
                int bauAgora = noBau(b);
                if (bauAgora < 0) {
                    aguardando = true;
                    fail("there is no chest I can read at " + Actions.fmt(bau) + " in " + dim + ", so I cannot check the delivery");
                    return;
                }
                Recibo.Avaliacao a = r.avaliar(bauAgora, Inv.count(p, isItem), false);
                ClaudeCompanion.LOG.info("RECIBO_REABERTO tarefa={} {} {}", taskId, a.resultado(), a.texto());
                switch (a.resultado()) {
                    case CONFIRMADA -> entregue += r.entregar;
                    case NAO_FEITA -> {}
                    case PARCIAL -> entregue += r.entregar - a.faltam();
                    default -> {
                        aguardando = true;
                        fail(a.texto());
                        return;
                    }
                }
                b.tasks.fecharRecibo(taskId);
            }
            case 1 -> {
                int need = total - entregue;
                if (need <= 0) {
                    ok("delivered " + entregue + " " + item.replace("minecraft:", "") + " to the chest at " + Actions.fmt(bau) + ".");
                    return;
                }
                int have = Inv.count(p, isItem);
                if (have >= need) {
                    phase = 2;
                    return;
                }
                if (isFonte == null) {
                    fail("I have " + have + " " + item + " and need " + need + ", and nothing to make more from");
                    return;
                }
                // Smelt only what is missing; a batch already in a furnace nearby is picked up too.
                inner = new Actions.Smelt(isFonte, fonte, need - have, null);
                inner.taskId = taskId;
            }
            case 2 -> {
                if (p.level() != nivel(b)) {
                    aguardando = true;
                    fail(outraDimensao(p));
                    return;
                }
                if (noLugar(b, p)) {
                    b.nav.stop(p);
                    phase = conferirAoChegar ? 0 : 3;
                    conferirAoChegar = false;
                    return;
                }
                inner = new Actions.Chegar(bau);
            }
            case 3 -> {
                if (!noLugar(b, p)) {
                    phase = 2; // a pause or a reflex took it away: not from afar, nor through a wall
                    return;
                }
                Container c = noBau(b) < 0 ? null : Actions.ContainerOp.containerAt(nivel(b), bau);
                if (c == null) {
                    fail("there is no chest at " + Actions.fmt(bau));
                    return;
                }
                Recibo r = b.tasks.recibo(taskId);
                if (r == null) {
                    int c0 = noBau(b), m0 = Inv.count(p, isItem);
                    r = new Recibo(taskId, item, p.level().dimension().identifier().toString(), bau.getX(), bau.getY(), bau.getZ(), c0, m0,
                            Math.min(total - entregue, m0));
                    b.tasks.registrarRecibo(r);
                }
                if (pararAntesDeTransferir) {
                    if (!toldStop) ClaudeCompanion.LOG.info("ENTREGA_PARADA_ANTES_DE_TRANSFERIR tarefa={}", taskId);
                    toldStop = true;
                    status = "test hook: stopped before the transfer";
                    return;
                }
                toldStop = false;
                int c0 = r.bauInicial, m0 = r.mochilaInicial, n = r.entregar;
                Body.lookAt(p, Vec3.atCenterOf(bau));
                int left = n;
                for (int i = 0; i < 36 && left > 0; i++) {
                    ItemStack s = p.getInventory().getItem(i);
                    if (!isItem.test(s)) continue;
                    int k = Math.min(left, s.getCount());
                    int put = k - Actions.ContainerOp.insert(c, s.copyWithCount(k));
                    s.shrink(put);
                    left -= put;
                    if (put < k) break;
                }
                c.setChanged();
                movidos = n - left;
                ClaudeCompanion.LOG.info("ENTREGA_TRANSFERIU tarefa={} n={} bau_antes={} mochila_antes={}", taskId, movidos, c0, m0);
                phase = 4;
            }
            case 4 -> {
                if (pararAposTransferir) {
                    if (!toldStop) ClaudeCompanion.LOG.info("ENTREGA_PARADA_APOS_TRANSFERIR tarefa={}", taskId);
                    toldStop = true;
                    status = "test hook: stopped after the transfer";
                    return;
                }
                Recibo r = b.tasks.recibo(taskId);
                if (r == null) {
                    phase = 1;
                    return;
                }
                int bauAgora = noBau(b), bag = Inv.count(p, isItem);
                if (bauAgora < 0) {
                    aguardando = true;
                    fail("the chest at " + Actions.fmt(bau) + " cannot be read right after the transfer, so I cannot check it");
                    return;
                }
                if (movidos < r.entregar && bauAgora == r.bauInicial + movidos && bag == r.mochilaInicial - movidos) {
                    // The chest refused the rest (full): keep what went in, stop with a clear reason, no loop.
                    entregue += movidos;
                    b.tasks.fecharRecibo(taskId);
                    ClaudeCompanion.LOG.info("ENTREGA_BAU_CHEIO tarefa={} entrou={} de={}", taskId, movidos, r.entregar);
                    fail("chest full: delivered " + movidos + " of " + r.entregar + " here (" + entregue + " of " + total + " in total)");
                    return;
                }
                Recibo.Avaliacao a = r.avaliar(bauAgora, bag, false);
                ClaudeCompanion.LOG.info("ENTREGA_CONFERIDA tarefa={} {} {}", taskId, a.resultado(), a.texto());
                if (a.resultado() == Recibo.Resultado.CONFIRMADA) {
                    entregue += r.entregar;
                    b.tasks.fecharRecibo(taskId);
                    phase = 1;
                    return;
                }
                aguardando = true;
                fail(a.texto());
            }
            default -> phase = 1;
        }
    }
}
