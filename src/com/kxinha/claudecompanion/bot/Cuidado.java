package com.kxinha.claudecompanion.bot;

import java.util.Locale;
import java.util.Set;

import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.calc.Autocuidado;
import com.kxinha.claudecompanion.calc.Calculadora;
import com.kxinha.claudecompanion.calc.Trilha;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.warden.Warden;

/**
 * Once a second, while a task of the queue works, may it go on, or is what it has left only enough for
 * the way back? Autocuidado decides; this reads the world and walks back. The rest is done by who does it anyway: Viver heals
 * and hunts, a pickaxe is a step like any other (Persistencia.consegue), and what has no way is a fear (TaskQueue.medo). It
 * runs after every reflex (lava, fight, eating), so they always come first, and never during the owner's controls. Server thread.
 */
final class Cuidado {
    /** Work that takes it away from where it began. Going somewhere, handing things over or smelting is not cut off. */
    private static final Set<String> TIPOS = Set.of("mine", "explore", "collect_items", "requisito");
    /** Damage that is an accident with its own reflex, not something the place does every minute. */
    static final Set<String> ACIDENTES = Set.of("fall", "lava", "inFire", "onFire", "hotFloor", "flyIntoWall", "drown", "inWall", "outOfWorld");
    private static final int SEGUNDO = 20, PASSAGEM_DE_NOVO = 600, JANELA_DANO = 6000;
    /** A way back shorter than this is no trip: it is there already. */
    private static final double CURTA = 100;
    /** What a common monster may do to it in the dark, before armor, with none in sight. */
    private static final double GOLPE_COMUM = 4;
    /** Digging through by hand for longer than this is told to the owner. */
    private static final double AVISA_PASSAGEM = 2400;

    private final Bot b;
    private final Autocuidado conta = new Autocuidado();
    private final Trilha trilha = new Trilha();
    /** The task somebody asked for (not its steps), where it began, and since when this trail follows it. */
    private long raiz = -1;
    private BlockPos inicio;
    private String dimensao;
    private int desde;
    private int ux, uy, uz;

    /** On its way back to where the task began: the step it was at, since when. */
    private boolean voltando;
    private long tarefa;
    private int voltaEm;
    /** The health it began to rest with, -1 when that was looked at already. */
    private float vidaNoDescanso = -1;
    private int descansoEm;
    private double limite;
    private PathSearch.Goal casa;
    /** It rested and did not heal (natural healing off): until this tick resting does not count as a way out. */
    private int semCuraAte;
    private int passagemEm = -PASSAGEM_DE_NOVO;
    private Calculadora.Autorizacao autorizacao;

    private long nsSoma, nsMax;
    private int nsTicks;
    private int desligadoAte;

    Cuidado(Bot b) {
        this.b = b;
    }

    // ---- Where it came from

    /** The queue starts (or resumes) a step of this task. */
    void comecou(Task r, ServerPlayer p) {
        if (r.partida == null) r.partida = p.blockPosition().getX() + " " + p.blockPosition().getY() + " " + p.blockPosition().getZ() + " " + p.level().dimension().identifier();
        voltando = false; // a walk back cut off by "pare", an order or death does not go on where it was
        if (r.id() == raiz) return;
        raiz = r.id();
        String[] s = r.partida.split(" ", 4);
        inicio = new BlockPos(Integer.parseInt(s[0]), Integer.parseInt(s[1]), Integer.parseInt(s[2]));
        dimensao = s[3];
        desde = b.tickCount;
        autorizacao = null;
        recomecar(p);
    }

    /** What lies between here and the start is unknown: a straight line and half of it again. */
    private void recomecar(ServerPlayer p) {
        BlockPos c = p.blockPosition();
        trilha.comecar(c.getX(), c.getY(), c.getZ(), 1.5 * Math.sqrt(c.distSqr(inicio)) * CustoRota.ANDAR);
        ux = c.getX();
        uy = c.getY();
        uz = c.getZ();
    }

    /** Every tick, whoever has the body: a new cell goes into the trail. */
    void observar(ServerPlayer p) {
        if (raiz < 0) return;
        int x = p.getBlockX(), y = p.getBlockY(), z = p.getBlockZ();
        if (x == ux && y == uy && z == uz) return;
        boolean livre = p.onClimbable() || p.isInWater();
        if (!livre && !p.onGround()) return;
        long t0 = System.nanoTime();
        ux = x;
        uy = y;
        uz = z;
        if (!trilha.passo(x, y, z, livre)) recomecar(p);
        nsSoma += System.nanoTime() - t0;
    }

    // ---- Every tick, after the reflexes

    /** True when it used the body this tick, instead of the task's action. */
    boolean tick(ServerPlayer p, Action a) {
        long t0 = System.nanoTime();
        boolean anda = voltando; // that time is the walk's, not this check's
        try {
            return b.tickCount >= desligadoAte && andar(p, a);
        } catch (RuntimeException e) {
            // A defect here must not cost the task: it goes on as before for five minutes.
            ClaudeCompanion.LOG.warn("CUIDADO_DESLIGADO por 5 min", e);
            desligadoAte = b.tickCount + 6000;
            voltando = false;
            return false;
        } finally {
            long ns = anda ? 0 : System.nanoTime() - t0;
            nsSoma += ns;
            nsMax = Math.max(nsMax, ns);
            if (++nsTicks >= 6000) {
                ClaudeCompanion.LOG.info("CUIDADO_CUSTO {}", medidas());
                nsSoma = nsMax = nsTicks = 0;
            }
        }
    }

    /** The cost so far, for the log and the tests (without the walk back, that is Nav's). */
    String medidas() {
        return String.format(Locale.ROOT, "media_us=%.1f max_ms=%.2f ticks=%d", nsSoma / 1e3 / Math.max(1, nsTicks), nsMax / 1e6, nsTicks);
    }

    private boolean andar(ServerPlayer p, Action a) {
        Task t = b.tasks.currentTask();
        boolean dela = t != null && a == TaskQueue.acao(t) && !a.done();
        if (voltando && (!dela || t.id() != tarefa)) voltando = false; // another order, "pare": whoever took the body has stopped the walk
        if (!dela) return false;
        boolean olha = b.tickCount % SEGUNDO == 7;
        if (!voltando) return olha && olhar(p, t, a);
        if (autorizada() || olha && Autocuidado.descansou(quadro(p, t))) {
            ClaudeCompanion.LOG.info("RETORNO_LARGADO tarefa={} vida={}", t.id(), Math.round(p.getHealth()));
            seguir(p, a);
            return false;
        }
        if (!b.nav.indoPara(casa)) b.nav.go(casa, true); // a reflex had the body
        Nav.St st = b.nav.tick(p);
        if (st != Nav.St.WORKING || b.tickCount - voltaEm >= limite) chegou(p, t, a, st == Nav.St.ARRIVED);
        return true;
    }

    private void seguir(ServerPlayer p, Action a) {
        voltando = false;
        b.nav.stop(p);
        a.resumed();
    }

    /** Viver heals it here; the task goes on after that. */
    private boolean descansar(ServerPlayer p, Task t, Action a) {
        if (!b.viver.descansar(p, Autocuidado.vidaParaSeguir(quadro(p, t)))) return false;
        seguir(p, a);
        vidaNoDescanso = p.getHealth();
        descansoEm = b.tickCount;
        ClaudeCompanion.LOG.info("CUIDADO_DESCANSA tarefa={} vida={}", t.id(), Math.round(p.getHealth()));
        return true;
    }

    /** Once a second. True when it took the body or the task was paused. */
    private boolean olhar(ServerPlayer p, Task t, Action a) {
        if (raiz < 0 || !b.viver.ocupado().isEmpty() || !a.interruptible() || b.tickCount - b.combatTick < 3 * SEGUNDO || !p.onGround() && !p.isInWater()
                || !p.level().dimension().identifier().toString().equals(dimensao)) return false;
        if (passagem(p, t)) return true;
        if (!TIPOS.contains(t.tipo())) return false;
        if (vidaNoDescanso >= 0) {
            if (b.tickCount - descansoEm > 1200 && p.getHealth() < vidaNoDescanso + 1) semCuraAte = b.tickCount + 12000;
            vidaNoDescanso = -1;
        }
        boolean regra = p.getFoodData().getFoodLevel() > 6 && b.tickCount % 200 < SEGUNDO && b.licoes.pedeComida(p, t);
        if ((regra || p.getFoodData().getFoodLevel() <= 6) && b.viver.buscarComida(p)) {
            if (regra) b.licoes.aplicou(raiz);
            return true;
        }
        var q = quadro(p, t);
        if (autorizada() && autorizacao == null) autorizacao = new Calculadora.Autorizacao(raiz);
        var d = conta.avaliar(q, autorizada() ? autorizacao : null);
        if (d.segura()) b.registro.seguro(String.format(Locale.ROOT, "vida %.0f, volta de %.0f s", q.vida(), q.volta() / 20));
        switch (d.ordem()) {
            case SEGUIR -> {
                if (!d.aviso().isEmpty()) b.say(d.aviso());
                return false;
            }
            case DESCANSAR -> {
                return descansar(p, t, a);
            }
            case REPOR -> {
                ClaudeCompanion.LOG.info("REPOR tarefa={} falta=picareta usos={} niveis={} blocos={}", t.id(), q.usosPicareta(), q.niveis(), q.blocos());
                if (!b.tasks.reporPicareta(p)) medo(p, t, d.falta(), d.conta());
                return true;
            }
            case SEGURAR -> {
                medo(p, t, d.falta(), d.conta());
                return true;
            }
            default -> {
                voltando = true;
                tarefa = t.id();
                voltaEm = b.tickCount;
                contaDaVolta = d.conta();
                ClaudeCompanion.LOG.info("RETORNO tarefa={} motivo={} vida={} golpe={} dano_min={} volta={}t", t.id(), d.falta(), Math.round(q.vida()),
                        Math.round(q.golpe()), Math.round(q.danoPorMinuto()), Math.round(q.volta()));
                if (trilha.ticks() < CURTA) {
                    chegou(p, t, a, true);
                    return true;
                }
                if (!d.aviso().isEmpty()) {
                    b.say(d.aviso());
                    b.tasks.avisou(raiz);
                }
                casa = PathSearch.near(inicio.getX() + 0.5, inicio.getY(), inicio.getZ() + 0.5, 1.5);
                limite = 1200 + 3 * trilha.ticks();
                b.nav.go(casa, true);
                return true;
            }
        }
    }

    private String contaDaVolta = "";

    /** Where the task began, or as near as it got: heals or gets food by itself and goes on; only without either it is a fear. */
    private void chegou(ServerPlayer p, Task t, Action a, boolean la) {
        ClaudeCompanion.LOG.info("RETORNO_CHEGOU tarefa={} chegou={} ticks={} vida={}", t.id(), la, b.tickCount - voltaEm, Math.round(p.getHealth()));
        seguir(p, a);
        if (podeCurar(p) ? descansar(p, t, a) : b.viver.buscarComida(p)) return;
        medo(p, t, "vida", contaDaVolta);
    }

    private void medo(ServerPlayer p, Task t, String falta, String conta) {
        voltando = false;
        double precisa = falta.equals("vida") ? Autocuidado.vidaSemMedo(quadro(p, t)) : usosDePicareta(p);
        b.tasks.medo(raiz, falta, precisa, "too risky: " + conta, "parei a tarefa #" + raiz + " em " + Actions.fmt(p.blockPosition()) + ". " + conta
                + " Não tenho como resolver isso agora. Volto sozinho quando passar; para eu ir já, com esse risco, diga 'continue mesmo assim'.");
    }

    // ---- What the decision looks at

    private boolean autorizada() {
        return b.tasks.autorizada(raiz);
    }

    private boolean podeCurar(ServerPlayer p) {
        return b.tickCount >= semCuraAte && Bot.canHeal(p);
    }

    private Autocuidado.Quadro quadro(ServerPlayer p, Task t) {
        // After the next step: what is left of the route it is on is walked back too.
        int[] passo = voltando ? new int[2] : b.nav.falta();
        int niveis = trilha.niveis() + passo[1], usos = -1, blocos = 0;
        boolean refaz = false;
        String pic = niveis > 0 ? b.tasks.picaretaDe(t) : null;
        if (pic != null) {
            usos = usosDePicareta(p);
            blocos = Inv.count(p, Inv.colocavel(p)); // the stone it mined too: on the way back it is worth spending
            if (usos >= 0 && niveis > blocos) refaz = b.tasks.refazPicareta(pic, p);
        }
        return new Autocuidado.Quadro(raiz, p.getHealth(), p.getMaxHealth(), danoPorMinuto(), golpe(p), trilha.ticks() + passo[0] * CustoRota.ANDAR, niveis, blocos, usos, 1,
                podeCurar(p), refaz, t.id() * 100_000L + t.feitoTotal());
    }

    /** Uses left in all its pickaxes, but for the 2 each keeps; -1 without any. */
    static int usosDePicareta(ServerPlayer p) {
        long n = -1;
        for (int i = 0; i < 36; i++) {
            var s = p.getInventory().getItem(i);
            if (s.isEmpty() || !s.is(ItemTags.PICKAXES)) continue;
            n = Math.max(0, n) + (s.isDamageableItem() ? Math.max(0, s.getMaxDamage() - s.getDamageValue() - 2) : Integer.MAX_VALUE);
        }
        return (int) Math.min(Integer.MAX_VALUE, n);
    }

    private double danoPorMinuto() {
        int de = Math.max(desde, b.tickCount - JANELA_DANO);
        double soma = 0;
        for (var r : b.danos()) if (r.tick() >= de && !ACIDENTES.contains(r.source())) soma += r.value();
        return soma / Math.max(2, (b.tickCount - de) / 1200.0);
    }

    /** The hardest hit to expect: the strongest monster near that sees it, or a common one in the dark. Creepers and the Warden are the reflexes' business. */
    private double golpe(ServerPlayer p) {
        if (p.level().getDifficulty() == Difficulty.PEACEFUL) return 0;
        double d = p.level().getMaxLocalRawBrightness(p.blockPosition()) < 8 ? GOLPE_COMUM : 0;
        for (Mob m : p.level().getEntitiesOfClass(Mob.class, p.getBoundingBox().inflate(16), m -> m.isAlive() && m instanceof Enemy && !(m instanceof Creeper) && !(m instanceof Warden))) {
            var at = m.getAttribute(Attributes.ATTACK_DAMAGE);
            double g = Math.max(3, at == null ? 0 : Math.min(1000, at.getValue()));
            if (g > d && (m.getTarget() == p || m.hasLineOfSight(p))) d = g;
        }
        return d == 0 ? 0 : Calculadora.golpe(d, p.getAttributeValue(Attributes.ARMOR), p.getAttributeValue(Attributes.ARMOR_TOUGHNESS));
    }

    // ---- Getting what it lacks

    /**
     * The route goes through rock by hand: is it quicker to make a pickaxe first? Looked at once for a while and only for
     * a route with something in it; the queue does the sum, the same as for any optional tool.
     */
    private boolean passagem(ServerPlayer p, Task t) {
        double[] rota = b.nav.naMao();
        int n = (int) rota[0];
        if (n < 2 || t.tipo().equals("requisito") || b.tickCount - passagemEm < PASSAGEM_DE_NOVO || usosDePicareta(p) > 0) return false;
        passagemEm = b.tickCount;
        double ticks = rota[1];
        if (b.tasks.picaretaParaPassar(p, n, ticks)) return true;
        ClaudeCompanion.LOG.info("PASSAGEM_NA_MAO tarefa={} blocos={} ticks={}", t.id(), n, Math.round(ticks));
        if (ticks >= AVISA_PASSAGEM) {
            passagemEm = b.tickCount + 5 * PASSAGEM_DE_NOVO; // said once for this passage
            b.say("Sem picareta em " + Actions.fmt(p.blockPosition()) + "; vou abrir passagem na mão, uns " + Math.round(ticks / 1200) + " min.");
        }
        return false;
    }
}
