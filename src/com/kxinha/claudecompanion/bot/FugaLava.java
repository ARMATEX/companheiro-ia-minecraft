package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.bot.LavaRegra.Pos;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.phys.Vec3;

/**
 * Reflexo de lava, um por bot. Recua quando a lava que escorre esta a 1 bloco e vai chegar nele; na lava ou em chamas por
 * causa dela, joga a agua nos pes (fora do Nether), sai por um caminho que existe de verdade, tapa de onde ela vem e so
 * para onde ela nao alcanca. Depois recolhe a agua e, por um tempo, nenhum caminho passa por ali. As contas sao de
 * {@link LavaRegra}. Server thread.
 */
final class FugaLava {
    private static final int LEMBRAR_TICKS = 400, CONTATO_TICKS = 200, AGUA_TICKS = 200;
    private static final int MAX_BLOCOS = 6, MAX_CALCADA = 24;

    private boolean ativa;
    /** Pes em cima de cada bloco que ele pos na lava para sair por cima. */
    private final Set<Pos> ilha = new HashSet<>();
    private int calcada;
    private int desde, contato = Integer.MIN_VALUE / 2, blocos, perigoAte;
    private int recuos;
    private BlockPos agua;
    private int aguaEm;
    private int calmaAte;
    /** Saiu por tempo, sem lugar melhor: perto dali so o contato dispara, para nao prender o corpo em ciclos. */
    private int silencioAte;
    private BlockPos silencioEm;
    /** A caminhada em curso e a de buscar a agua. */
    private boolean rotaMinha;
    private net.minecraft.resources.ResourceKey<Level> dim;
    /** Por onde ele veio, do mais antigo para o mais novo. */
    private final Set<Pos> trilha = new LinkedHashSet<>();
    /** A fonte em que a obsidiana esta sendo feita agora, e quantas vezes ele morreu na lava em cada uma (nesta sessao). */
    String fonte = "";
    private final Map<String, Integer> mortes = new HashMap<>();

    static String chave(ServerLevel lvl, BlockPos f) {
        return lvl.dimension().identifier() + " " + f.asLong();
    }

    /** Vezes que ele precisou fugir ou recuar: quem trabalha perto de lava compara para replanejar. */
    int recuos() {
        return recuos;
    }

    int mortesEm(ServerLevel lvl, BlockPos f) {
        return mortes.getOrDefault(chave(lvl, f), 0);
    }

    /** A agua jogada na fuga, para quem vai recolher; deixa de ser cuidada aqui. */
    BlockPos tomarAgua() {
        BlockPos a = agua;
        agua = null;
        return a;
    }

    /** Quem jogou agua parou com ela no chao, longe demais para pegar na hora: o reflexo a leva de volta. */
    void guardarAgua(Bot b, BlockPos a) {
        agua = a;
        aguaEm = b.tickCount;
    }

    /** Ele abriu a lava de proposito, com a agua na mao: so o contato dispara a fuga ate la. */
    void calma(int ateTick) {
        calmaAte = ateTick;
    }

    void morreu(Bot b, DamageSource src) {
        boolean lava = src != null && src.is(net.minecraft.tags.DamageTypeTags.IS_FIRE) && b.tickCount - contato < 600;
        if (lava && !fonte.isEmpty()) {
            int n = mortes.merge(fonte, 1, Integer::sum);
            ClaudeCompanion.LOG.info("LAVA_MORTE fonte={} vez={}", fonte, n);
        }
        ativa = false;
        agua = null;
        trilha.clear();
        contato = Integer.MIN_VALUE / 2;
    }

    // Leitura do mundo

    static LavaRegra.Terreno terreno(World w) {
        return terreno(w, false);
    }

    /** aguaAberta: conta como se a agua ja tivesse voltado ao balde (a jogada na fuga so segura a lava enquanto fica). */
    private static LavaRegra.Terreno terreno(World w, boolean aguaAberta) {
        return new LavaRegra.Terreno() {
            @Override public int lava(int x, int y, int z) {
                BlockState s = w.state(x, y, z);
                if (s == null || !World.isLava(s)) return LavaRegra.NADA;
                var f = s.getFluidState();
                if (f.isSource()) return LavaRegra.FONTE;
                return f.hasProperty(FlowingFluid.FALLING) && f.getValue(FlowingFluid.FALLING) ? LavaRegra.CAINDO : Math.min(7, f.getAmount());
            }

            @Override public boolean vazia(int x, int y, int z) {
                BlockState s = w.state(x, y, z);
                return s != null && s.canBeReplaced() && !(World.isLava(s) && s.getFluidState().isSource());
            }

            @Override public boolean escorre(int x, int y, int z) {
                BlockState s = w.state(x, y, z);
                return s != null && s.canBeReplaced() && (s.getFluidState().isEmpty() || aguaAberta && World.isWater(s));
            }

            @Override public boolean corpo(int x, int y, int z) {
                BlockState s = w.state(x, y, z);
                return s != null && (World.isLava(s) || w.passable(x, y, z) || w.feetOk(x, y, z));
            }

            @Override public boolean chao(int x, int y, int z) {
                return w.floor(x, y - 1, z);
            }
        };
    }

    private static int queda(ServerLevel lvl) {
        return lvl.dimension() == Level.NETHER ? 1 : 2;
    }

    /** Onde a lava num raio do bot ainda pode chegar. */
    static Set<Pos> alcance(ServerPlayer p, LavaRegra.Mundo m, int raio) {
        List<Pos> l = new ArrayList<>();
        for (BlockPos q : Actions.findBlocks(p, World::isLava, raio, 6000, null)) l.add(new Pos(q.getX(), q.getY(), q.getZ()));
        return LavaRegra.alcance(m, l, queda(p.level()), 6000);
    }

    /**
     * Para os caminhos perto de lava. nivel 2: nem ao lado (diagonal tambem, o corpo raspa) nem onde ela vai chegar;
     * nivel 1: so nao dentro nem onde ela vai chegar.
     */
    static PathSearch.Evita evita(LavaRegra.Mundo comAlcance, int nivel) {
        return (x, y, z) -> LavaRegra.noCorpo(comAlcance, x, y, z) || nivel >= 2 && (!LavaRegra.segura(comAlcance, x, y, z)
                || comAlcance.lava(x + 1, y, z + 1) != 0 || comAlcance.lava(x + 1, y, z - 1) != 0 || comAlcance.lava(x - 1, y, z + 1) != 0 || comAlcance.lava(x - 1, y, z - 1) != 0);
    }

    // Reflexo

    /** True quando o corpo e dele neste tick. */
    boolean tick(Bot b, ServerPlayer p) {
        ServerLevel lvl = p.level();
        if (b.nav.perigo != null && (b.tickCount > perigoAte || lvl.dimension() != dim)) b.nav.perigo = null;
        if (agua != null && dim != null && lvl.dimension() != dim) agua = null; // ficou na outra dimensao
        dim = lvl.dimension();
        BlockPos pe = BlockPos.containing(p.getX(), p.getY() + 0.05, p.getZ());
        boolean lava = p.isInLava();
        if (lava) contato = b.tickCount;
        World w = new World(lvl);
        LavaRegra.Terreno t = terreno(w);
        if (!ativa) {
            if (!lava) {
                boolean chegando = b.tickCount % 4 == 0 && b.tickCount > calmaAte
                        && !(b.tickCount < silencioAte && silencioEm.distSqr(pe) <= 4) && chegando(p, t, pe);
                if (!chegando) {
                    if (p.onGround() && b.tickCount % 4 == 0) lembrar(t, pe);
                    return agua != null && recolher(b, p, lvl);
                }
            }
            ativa = true;
            desde = b.tickCount;
            blocos = calcada = 0;
            ilha.clear();
            recuos++;
            b.nav.stop(p);
            rotaMinha = false;
            if (p.isUsingItem()) p.stopUsingItem();
            ClaudeCompanion.LOG.info("{} em {} vida={} tarefa={}", lava ? "LAVA_CONTATO" : "LAVA_RECUA", Actions.fmt(pe), Math.round(p.getHealth()), Body.tarefaAtual);
        }
        if (agua == null && (lava || p.isOnFire() && b.tickCount - contato < CONTATO_TICKS)) jogarAgua(b, p, lvl);
        if (agua != null) t = terreno(w, true);

        Set<Pos> alc = alcancePerto(p, t, pe);
        LavaRegra.Mundo m2 = LavaRegra.comAlcance(t, alc);
        Pos aqui = new Pos(pe.getX(), pe.getY(), pe.getZ());
        double cx = pe.getX() + 0.5, cz = pe.getZ() + 0.5;
        boolean pronto = !lava && t.chao(aqui.x(), aqui.y(), aqui.z()) && LavaRegra.segura(m2, aqui.x(), aqui.y(), aqui.z());
        List<Pos> rota = List.of();
        if (!pronto || ilha.contains(aqui)) {
            rota = LavaRegra.fuga(t, alc, aqui, trilha, ilha, 14, 1500);
            // Na lava ele anda 0,04 bloco por tick e leva 4 de dano a cada 10: 1,5 bloco mata. Com bloco, sai por cima.
            if (rota.size() > 1 && t.lava(rota.get(1).x(), rota.get(1).y(), rota.get(1).z()) != LavaRegra.NADA && calcar(p, t, pe, rota.get(1), lava))
                rota = LavaRegra.fuga(t, alc, aqui, trilha, ilha, 14, 1500);
            // Numa ilha, sem bloco para continuar: fica nela, nunca volta para a lava.
            pronto = pronto && (rota.size() < 2 || t.lava(rota.get(1).x(), rota.get(1).y(), rota.get(1).z()) != LavaRegra.NADA);
        }
        if (pronto && Math.hypot(cx - p.getX(), cz - p.getZ()) < 0.25 || !lava && b.tickCount - desde > 200) {
            ativa = false;
            perigoAte = b.tickCount + LEMBRAR_TICKS;
            b.nav.perigo = evita(m2, 1);
            if (!pronto) {
                silencioAte = b.tickCount + 400;
                silencioEm = pe;
            }
            p.zza = 0;
            ClaudeCompanion.LOG.info("LAVA_SAIU em {} depois de {}t vida={} {}", Actions.fmt(pe), b.tickCount - desde, Math.round(p.getHealth()), pronto ? "" : "sem lugar melhor");
            return true;
        }
        if (blocos < MAX_BLOCOS && b.tickCount % 3 == 0) tapar(p, t, pe, rota, lava);

        Pos n = rota.size() > 1 ? rota.get(1) : aqui;
        if (rota.isEmpty() && !pronto) {
            // Sem saida a pe: fica com a cabeca fora e vai pondo blocos; nunca anda as cegas lava adentro.
            p.zza = 0;
            p.setJumping(lava);
            return true;
        }
        Body.face(p, n.x() + 0.5, n.z() + 0.5);
        p.zza = 1;
        p.setSprinting(false);
        // Pular na poca rasa so o deixa boiando no lugar: so para subir, ou quando nao ha chao.
        p.setJumping(n.y() > pe.getY() && (p.onGround() || lava) || lava && !t.chao(aqui.x(), aqui.y(), aqui.z()) || p.horizontalCollision && p.onGround());
        return true;
    }

    /**
     * Poe o bloco sem ele entrar na lista da tarefa: a mineracao desmonta no fim tudo o que a tarefa pos, e estes seguram
     * lava. Se for do material pedido, conta como perda e ele coleta de novo.
     */
    static boolean por(ServerPlayer p, BlockPos q) {
        long tarefa = Body.tarefaAtual;
        Body.tarefaAtual = 0;
        try {
            return Body.place(p, q) == null;
        } finally {
            Body.tarefaAtual = tarefa;
        }
    }

    /**
     * Poe um bloco na proxima celula da rota, que tem lava (fonte tambem), para subir nele: de cima, a lava nao encosta. Se
     * o corpo ja invade aquela celula, serve qualquer uma ao lado. True se pos.
     */
    private boolean calcar(ServerPlayer p, LavaRegra.Terreno t, BlockPos pe, Pos prox, boolean naLava) {
        if (calcada >= MAX_CALCADA || Inv.find(p, Inv.colocavel(p)) < 0) return false;
        List<BlockPos> tentar = new ArrayList<>();
        if (prox.x() != pe.getX() || prox.z() != pe.getZ()) tentar.add(new BlockPos(prox.x(), prox.y(), prox.z()));
        if (naLava) for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) if (!tentar.contains(pe.relative(d))) tentar.add(pe.relative(d));
        boolean livre = Inv.hold(p, Inv.entulhoLivre(p));
        if (!livre && !Inv.hold(p, Inv.colocavel(p))) return false;
        for (BlockPos q : tentar) {
            if (t.lava(q.getX(), q.getY(), q.getZ()) == LavaRegra.NADA || !t.corpo(q.getX(), q.getY() + 1, q.getZ()) || !t.corpo(q.getX(), q.getY() + 2, q.getZ())
                    || t.lava(q.getX(), q.getY() + 1, q.getZ()) != LavaRegra.NADA || p.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(q))) continue;
            Inv.prepararColoca("sair-da-lava", !livre);
            if (!por(p, q)) continue;
            calcada++;
            ilha.add(new Pos(q.getX(), q.getY() + 1, q.getZ()));
            return true;
        }
        return false;
    }

    private void lembrar(LavaRegra.Terreno t, BlockPos pe) {
        Pos a = new Pos(pe.getX(), pe.getY(), pe.getZ());
        if (!LavaRegra.segura(t, a.x(), a.y(), a.z())) return;
        trilha.remove(a);
        trilha.add(a);
        if (trilha.size() > 40) trilha.remove(trilha.iterator().next());
    }

    /** Lava encostada no corpo (diagonal tambem) ou logo acima, que ainda vai entrar na celula dele. */
    private static boolean chegando(ServerPlayer p, LavaRegra.Terreno t, BlockPos pe) {
        boolean perto = false;
        for (int dy = 0; dy <= 3 && !perto; dy++) for (int dx = -1; dx <= 1 && !perto; dx++) for (int dz = -1; dz <= 1 && !perto; dz++)
            if (t.lava(pe.getX() + dx, pe.getY() + dy, pe.getZ() + dz) != LavaRegra.NADA) perto = true;
        return perto && LavaRegra.noCorpo(LavaRegra.comAlcance(t, alcancePerto(p, t, pe, true)), pe.getX(), pe.getY(), pe.getZ());
    }

    private static Set<Pos> alcancePerto(ServerPlayer p, LavaRegra.Terreno t, BlockPos pe) {
        return alcancePerto(p, t, pe, false);
    }

    /** soAndando: so a lava que o jogo ainda vai mover (tick marcado); um riacho parado nao chega a lugar nenhum. */
    private static Set<Pos> alcancePerto(ServerPlayer p, LavaRegra.Terreno t, BlockPos pe, boolean soAndando) {
        ServerLevel lvl = p.level();
        int r = p.level().dimension() == Level.NETHER ? 9 : 7;
        List<Pos> l = new ArrayList<>();
        for (BlockPos q : BlockPos.betweenClosed(pe.offset(-r, -2, -r), pe.offset(r, 6, r))) if (t.lava(q.getX(), q.getY(), q.getZ()) != LavaRegra.NADA
                && (!soAndando || lvl.getFluidTicks().hasScheduledTick(q, lvl.getFluidState(q).getType()))) l.add(new Pos(q.getX(), q.getY(), q.getZ()));
        return l.isEmpty() ? Set.of() : LavaRegra.alcance(t, l, queda(p.level()), 2000);
    }

    /** Agua nos pes: apaga o fogo e endurece a lava que encosta. */
    private void jogarAgua(Bot b, ServerPlayer p, ServerLevel lvl) {
        if (p.isInWater() || lvl.environmentAttributes().getDimensionValue(net.minecraft.world.attribute.EnvironmentAttributes.WATER_EVAPORATES)) return;
        int slot = Inv.find(p, st -> st.is(Items.WATER_BUCKET));
        if (slot < 0) return;
        Inv.select(p, slot);
        Body.setRot(p, p.getYRot(), 90f);
        p.gameMode.useItem(p, lvl, p.getMainHandItem(), InteractionHand.MAIN_HAND);
        if (p.getMainHandItem().is(Items.WATER_BUCKET)) return;
        BlockPos pe = p.blockPosition();
        for (int d = 1; d >= -5; d--) {
            BlockPos q = pe.above(d);
            if (lvl.getFluidState(q).is(FluidTags.WATER) && lvl.getFluidState(q).isSource()) {
                agua = q;
                aguaEm = b.tickCount;
                ClaudeCompanion.LOG.info("LAVA_AGUA nos pes, em {}", Actions.fmt(q));
                return;
            }
        }
    }

    /** Tapa a lava encostada que alimenta a dele (a de nivel mais alto primeiro), fora da rota; sem chao, poe um degrau. */
    private void tapar(ServerPlayer p, LavaRegra.Terreno t, BlockPos pe, List<Pos> rota, boolean naLava) {
        if (Inv.find(p, Inv.colocavel(p)) < 0) return;
        BlockPos alvo = null;
        if (naLava && !t.chao(pe.getX(), pe.getY(), pe.getZ())) alvo = pe.below();
        int melhor = 0;
        if (alvo == null) for (int dy = 0; dy <= 1; dy++) for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            BlockPos q = pe.relative(d).above(dy);
            int v = t.lava(q.getX(), q.getY(), q.getZ());
            if (v == LavaRegra.FONTE && !(naLava && rota.isEmpty())) continue; // nao gasta a fonte a toa
            if (v > melhor && !rota.contains(new Pos(q.getX(), q.getY(), q.getZ())) && !rota.contains(new Pos(q.getX(), q.getY() - 1, q.getZ()))) {
                melhor = v;
                alvo = q;
            }
        }
        if (alvo == null) return;
        boolean livre = Inv.hold(p, Inv.entulhoLivre(p));
        if (!livre && !Inv.hold(p, Inv.colocavel(p))) return;
        Inv.prepararColoca("tapar-lava", !livre);
        if (por(p, alvo)) blocos++;
    }

    /** Ja a salvo: leva a agua de volta. True enquanto cuida disso. */
    private boolean recolher(Bot b, ServerPlayer p, ServerLevel lvl) {
        if (b.tasks.paradoAgora()) {
            aguaEm = b.tickCount;
            return false;
        }
        if (p.isOnFire() || b.tickCount - contato < 20) return p.isInWater();
        var f = lvl.getFluidState(agua);
        if (!f.is(FluidTags.WATER) || !f.isSource() || b.tickCount - aguaEm > AGUA_TICKS + 200) {
            if (f.isSource()) b.session.event("Left the water I poured to escape lava at " + Actions.fmt(agua) + ".", false);
            agua = null;
            if (rotaMinha) b.nav.stop(p);
            rotaMinha = false;
            return false;
        }
        // A obsidiana tem o proprio jeito de recolher. No "pare" ele nao anda: a agua espera o continue.
        if (!fonte.isEmpty() && b.action != null) return false;
        if (!rotaMinha) b.nav.stop(p); // a rota em curso e da acao
        Vec3 t = Obsidiana.miraAgua(p, p.getEyePosition(), agua);
        if (t != null && Inv.hold(p, st -> st.is(Items.BUCKET))) {
            Body.lookAt(p, t);
            p.gameMode.useItem(p, lvl, p.getMainHandItem(), InteractionHand.MAIN_HAND);
            if (lvl.getFluidState(agua).isSource() && lvl.getFluidState(agua).is(FluidTags.WATER)) return true;
            ClaudeCompanion.LOG.info("LAVA_AGUA_RECOLHIDA {}", Actions.fmt(agua));
            agua = null;
            b.nav.stop(p);
            rotaMinha = false;
            return true;
        }
        if (b.nav.state() != Nav.St.WORKING) {
            if (b.tickCount % 20 != 0) return true;
            World w = new World(lvl);
            LavaRegra.Mundo m = terreno(w);
            final BlockPos a = agua;
            PathSearch.Goal perto = PathSearch.near(a.getX() + 0.5, a.getY() + 1, a.getZ() + 0.5, 4);
            b.nav.go(new PathSearch.Goal() {
                @Override public boolean reached(int x, int y, int z) {
                    return perto.reached(x, y, z) && w.floor(x, y - 1, z) && LavaRegra.segura(m, x, y, z)
                            && Obsidiana.miraAgua(p, new Vec3(x + 0.5, y + 1.62, z + 0.5), a) != null;
                }

                @Override public double h(int x, int y, int z) {
                    return perto.h(x, y, z);
                }
            }, false);
            b.nav.evitar(evita(m, 2));
            rotaMinha = true;
        }
        if (b.nav.tick(p) != Nav.St.WORKING) {
            b.nav.stop(p);
            rotaMinha = false;
        }
        return true;
    }
}
