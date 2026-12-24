package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.bot.LavaRegra.Pos;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Obsidiana a partir de qualquer fonte de lava alcancavel: segue a lava que escorre ate a fonte, para onde a lava
 * nao alcanca, joga a agua ao lado ou em cima, recolhe a agua, minera e repete. Quando a lava que escorre fecha o
 * caminho, tapa o fluxo com entulho; quando a fonte esta fechada na rocha, cava ate ela e abre um unico bloco, com a
 * agua na mao e um bloco para tapar. So quebra terreno natural e o entulho que ele mesmo pos; bloco de estrutura gerada
 * pelo jogo, so quando o dono mandou ir aquela lava.
 */
final class Obsidiana extends Action implements Action.Recontavel {
    private static final int RAIO = 32;
    private static final double ALCANCE = 4.3;
    /** Lava leva 30 ticks por bloco no mundo normal: a agua entra bem antes disso. */
    private static final int TICKS_PARA_JOGAR = 10;
    private static final int MAX_BALDES = 24;

    private enum Fase { ESCOLHER, IR, ABRIR, JOGAR, ESPERAR, RECOLHER, MINERAR, MINERAR_COM_AGUA, CORTAR_IR, SECAR, AFASTAR, IR_ALVO, SUBIR, JUNTAR, DESMONTAR }

    /** Face solida em que se clica para a agua cair em celula. */
    private record Face(BlockPos celula, BlockPos apoio, Direction face) {}

    /** Total na mochila (portal); com relativo, quantas ele minera nesta acao, contadas como no Mine. */
    private int want;
    private final boolean relativo;
    private final int raioPronta;
    /** A lava que o dono indicou, ou null. */
    private final BlockPos alvo;
    private int minadas;
    /** 2: nem ao lado da lava; 1: so quando nao ha outro caminho nem fluxo para tapar. */
    private int nivel = 2;
    /** Celulas que cada celula de agua molharia: a corrente empurra quem fica nelas. */
    private Map<Long, Set<Pos>> molha = new java.util.HashMap<>();
    /** 0: ponto seco; 1: em cima de um bloco de entulho, fora da corrente; 2: onde der. */
    private int modoPosto;
    /** Blocos que ele pos para ficar fora da agua: saem no fim. */
    private final List<BlockPos> poleiros = new ArrayList<>();
    /** Minerando com a agua no chao: o bloco de agora, quantas vezes recomecou cada um, e ha quanto tempo nao cava. */
    private BlockPos bloco;
    private final Map<Long, Integer> recomecos = new java.util.HashMap<>();
    private int semCavar, quebradasAqui;
    private BlockPos fonteDaAgua;
    /** Ele ja morreu na lava desta fonte: sem o nivel 1, e tapa o fluxo antes de chegar perto. */
    private boolean cauteloso;
    private int recuosVistos = -1, recuosAqui;
    private boolean foiAoAlvo;
    private BlockPos posto;
    private int fluxoAntes, fluxoParado;
    private final Set<Long> minhas = new HashSet<>();
    private final java.util.Map<Long, Boolean> estrutura = new java.util.HashMap<>();
    private final Set<Long> tried = new HashSet<>();
    /** Entulho que ele pos para tapar o fluxo: pode quebrar de novo. */
    private final Set<Long> postos = new HashSet<>();
    private Fase fase = Fase.ESCOLHER;
    private BlockPos fonte, abrir, agua;
    private List<Pos> caminho = List.of();
    private List<Face> faces = List.of();
    private Body.Digger digger;
    private Action mine;
    private int wait, baldes, cortes;
    private int ultimoTick = -1;
    private boolean procurouPronta, avisou;
    private String impede = "";

    Obsidiana(int want, boolean relativo, int raioPronta, BlockPos alvo) {
        super("obsidian");
        this.want = want;
        this.relativo = relativo;
        this.raioPronta = raioPronta;
        this.alvo = alvo;
    }

    @Override
    public int unidades() {
        return minadas + (mine instanceof Actions.Mine ? mine.unidades() : 0);
    }

    @Override
    public int pedido() {
        return want;
    }

    @Override
    public void recontar(int feitos, int pedido) {
        minadas = feitos - (mine instanceof Actions.Mine ? mine.unidades() : 0);
        want = pedido;
    }

    private int tem(ServerPlayer p) {
        return relativo ? unidades() : Inv.count(p, Vanilla.OBSIDIAN);
    }

    @Override
    void resumed() {
        super.resumed();
        if (mine != null) mine.resumed();
        // Parou no meio: a agua ja jogada ainda precisa voltar ao balde; o resto recomeca da escolha.
        if (mine == null) fase = agua != null ? Fase.RECOLHER : poleiros.isEmpty() ? Fase.ESCOLHER : Fase.JUNTAR;
        digger = null;
        bloco = null;
    }

    private static LavaRegra.Mundo mundo(World w) {
        return FugaLava.terreno(w);
    }

    /** O mundo contando tambem onde a lava ainda vai chegar: pontos de parada e caminhos usam este. */
    private static LavaRegra.Mundo comAlcance(ServerPlayer p, World w, BlockPos f) {
        LavaRegra.Mundo m = mundo(w);
        int raio = (int) Math.min(48, Math.max(20, Math.sqrt(f.distSqr(p.blockPosition())) + 8));
        return LavaRegra.comAlcance(m, FugaLava.alcance(p, m, raio));
    }

    private static BlockPos bp(Pos p) {
        return new BlockPos(p.x(), p.y(), p.z());
    }

    @Override
    void tick(Bot b, ServerPlayer p) {
        // Uma luta ou pausa longa (dentro do nether_portal ninguem chama resumed): ele pode estar em outro lugar.
        if (ultimoTick >= 0 && b.tickCount - ultimoTick > 40) resumed();
        ultimoTick = b.tickCount;
        ServerLevel lvl = p.level();
        snapshot(p);
        int have = tem(p);
        status = have + "/" + want + " obsidian" + (fonte == null ? "" : ", lava at " + Actions.fmt(fonte)) + ", " + fase.name().toLowerCase(java.util.Locale.ROOT);
        if (have >= want && agua == null && mine == null && poleiros.isEmpty()) {
            ok("have " + have + " obsidian." + gained(p));
            return;
        }
        if (fonte != null) b.fugaLava.fonte = FugaLava.chave(lvl, fonte);
        if (recuosVistos >= 0 && b.fugaLava.recuos() != recuosVistos) {
            // A lava chegou perto demais: o caminho e o ponto de parada nao valem mais.
            recuosAqui++;
            BlockPos jogada = b.fugaLava.tomarAgua();
            if (jogada != null) {
                fecharMina(b, p);
                agua = jogada;
                wait = 0;
                fase = Fase.RECOLHER;
            } else if (mine == null && agua == null && fonte != null) {
                if (recuosAqui > 3) desiste("the lava keeps reaching me there");
                else irAte(b, lvl);
            }
        }
        recuosVistos = b.fugaLava.recuos();
        if (agua == null && Inv.find(p, st -> st.is(Items.WATER_BUCKET)) < 0) agua = b.fugaLava.tomarAgua(); // a que ficou numa pausa
        if (agua != null && fase == Fase.ESCOLHER) fase = Fase.RECOLHER;
        switch (fase) {
            case ESCOLHER -> escolher(b, p, lvl, have);
            case IR -> ir(b, p, lvl);
            case ABRIR -> abrir(b, p, lvl);
            case JOGAR -> jogar(b, p, lvl);
            case ESPERAR -> {
                // A lava em volta endurece antes de a agua voltar ao balde.
                firmar(b, p, lvl);
                if (++wait >= 40) {
                    wait = 0;
                    b.nav.stop(p);
                    comecarComAgua(b, p, lvl, have);
                }
            }
            case RECOLHER -> recolher(b, p, lvl);
            case MINERAR -> minerar(b, p);
            case MINERAR_COM_AGUA -> minerarComAgua(b, p, lvl, have);
            case SUBIR -> subir(b, p);
            case JUNTAR -> juntar(b, p, have);
            case DESMONTAR -> desmontar(b, p);
            case CORTAR_IR -> cortar(b, p, lvl);
            case SECAR -> {
                // Sem alimentacao, a lava que escorre some aos poucos: espera enquanto o fluxo diminui.
                if (++wait % 10 == 0) {
                    int resta = LavaRegra.ondeCortar(mundo(new World(lvl)), caminho).size();
                    if (resta < fluxoAntes) fluxoParado = 0;
                    else fluxoParado += 10;
                    fluxoAntes = resta;
                    if (resta == 0 || fluxoParado >= 90 || wait >= 900) irAte(b, lvl);
                }
            }
            case AFASTAR -> {
                // Nao deu para tapar: sai de perto antes de pensar em outra fonte.
                if (b.nav.tick(p) != Nav.St.WORKING || ++wait > 200) {
                    b.nav.stop(p);
                    desiste("could not pour the water nor close the hole again");
                }
            }
            case IR_ALVO -> {
                Nav.St st = b.nav.tick(p);
                if (st == Nav.St.WORKING) return;
                String erro = b.nav.error;
                b.nav.stop(p);
                if (st == Nav.St.FAILED) fail("could not get near the lava at " + Actions.fmt(alvo) + " (" + erro + ")" + barreira(p, lvl, alvo));
                else {
                    foiAoAlvo = st == Nav.St.ARRIVED;
                    fase = Fase.ESCOLHER;
                }
            }
        }
    }

    /** A agua empurra: enquanto ela esta no chao, ele fica no lugar, ou recua para onde a lava nao alcanca. */
    private void firmar(Bot b, ServerPlayer p, ServerLevel lvl) {
        if (b.nav.state() == Nav.St.WORKING) {
            if (b.nav.tick(p) != Nav.St.WORKING) b.nav.stop(p);
            return;
        }
        World w = new World(lvl);
        LavaRegra.Mundo m = mundo(w);
        BlockPos pe = p.blockPosition();
        double dx = posto == null ? 0 : posto.getX() + 0.5 - p.getX(), dz = posto == null ? 0 : posto.getZ() + 0.5 - p.getZ();
        double fora = Math.hypot(dx, dz);
        if (!LavaRegra.segura(m, pe.getX(), pe.getY(), pe.getZ()) || fora > 1.5) {
            BlockPos c = posto == null ? pe : posto;
            PathSearch.Goal perto = PathSearch.near(c.getX() + 0.5, c.getY(), c.getZ() + 0.5, 4);
            b.nav.go(new PathSearch.Goal() {
                @Override public boolean reached(int x, int y, int z) {
                    return perto.reached(x, y, z) && firme(w, m, x, y, z);
                }

                @Override public double h(int x, int y, int z) {
                    return perto.h(x, y, z);
                }
            }, false);
        } else if (fora > 0.35) {
            Body.face(p, posto.getX() + 0.5, posto.getZ() + 0.5);
            p.zza = 1;
        }
    }

    /**
     * A obsidiana encostada em lava e minerada com a agua ainda por cima, que transforma a lava de baixo assim que
     * o bloco sai (a agua anda em 5 ticks, a lava em 30). A que nao tem agua em cima fica.
     */
    private boolean coberta(Bot b, ServerLevel lvl, World w, BlockPos q) {
        BlockState cima = w.state(q.above());
        return lvl.getBlockState(q).is(Blocks.OBSIDIAN) && pode(b, lvl, q) && cima != null && World.isWater(cima) && w.touchesLava(q.getX(), q.getY(), q.getZ());
    }

    private void comecarComAgua(Bot b, ServerPlayer p, ServerLevel lvl, int have) {
        bloco = null;
        digger = null;
        recomecos.clear();
        semCavar = quebradasAqui = 0;
        fase = have < want && proximo(b, p, lvl) != null ? Fase.MINERAR_COM_AGUA : Fase.RECOLHER;
        if (fase == Fase.MINERAR_COM_AGUA) ClaudeCompanion.LOG.info("OBSIDIANA_COM_AGUA lava encostada, minero de {} antes de recolher a agua de {} corrente_nos_pes={}",
                Actions.fmt(p.blockPosition()), Actions.fmt(agua), corrente(p));
    }

    /** A mais perto que ele alcanca de onde esta, sem sair do lugar: dentro da agua ele nao anda atras de nenhuma. */
    private BlockPos proximo(Bot b, ServerPlayer p, ServerLevel lvl) {
        World w = new World(lvl);
        Vec3 olho = p.getEyePosition();
        BlockPos pe = p.blockPosition(), melhor = null;
        double md = 4.4;
        for (BlockPos q : BlockPos.betweenClosed(pe.offset(-5, -5, -5), pe.offset(5, 2, 5))) {
            double d = olho.distanceTo(Vec3.atCenterOf(q));
            if (d >= md || q.equals(pe.below()) || recomecos.getOrDefault(q.asLong(), 0) >= 2 || !coberta(b, lvl, w, q)) continue;
            md = d;
            melhor = q.immutable();
        }
        return melhor;
    }

    /** Agua que anda nos pes ou no corpo: empurra. */
    private static boolean corrente(ServerPlayer p) {
        ServerLevel lvl = p.level();
        var c = p.getBoundingBox().deflate(0.001);
        for (BlockPos q : BlockPos.betweenClosed(BlockPos.containing(c.minX, c.minY, c.minZ), BlockPos.containing(c.maxX, c.maxY, c.maxZ))) {
            var f = lvl.getFluidState(q);
            if (f.is(FluidTags.WATER) && f.getFlow(lvl, q).lengthSqr() > 1e-4) return true;
        }
        return false;
    }

    /** Volta ao ponto de parada contra a corrente. True quando esta nele. */
    private boolean noPosto(ServerPlayer p) {
        if (posto == null) return true;
        double dx = posto.getX() + 0.5 - p.getX(), dz = posto.getZ() + 0.5 - p.getZ(), d = Math.hypot(dx, dz);
        if (d > 0.15) {
            Body.face(p, posto.getX() + 0.5, posto.getZ() + 0.5);
            p.zza = 1;
        }
        return d < 0.6;
    }

    /**
     * Um bloco por vez, parado no posto. Enquanto a quebra avanca nao ha limite (sao ~190 ticks por obsidiana); 5 s sem
     * cavar, ou o mesmo bloco recomecado 2 vezes, e a agua volta ao balde e ele troca de fonte.
     */
    private void minerarComAgua(Bot b, ServerPlayer p, ServerLevel lvl, int have) {
        boolean cavou = false;
        World w = new World(lvl);
        if (bloco == null || !coberta(b, lvl, w, bloco)) {
            if (digger != null) digger.cancel(p);
            digger = null;
            bloco = (relativo ? have : have + quebradasAqui) < want && Inv.find(p, Vanilla.DIAMOND_PICK) >= 0 && Inv.freeSlots(p) > 0 ? proximo(b, p, lvl) : null;
            if (bloco == null) {
                acabarComAgua(p, "nenhuma outra ao alcance");
                return;
            }
        }
        boolean perto = noPosto(p);
        if (digger == null && (perto || !corrente(p))) digger = new Body.Digger(bloco).coletar(); // so comeca do lugar certo
        if (digger != null) {
            float andar = p.zza;
            float yaw = p.getYRot();
            int r = digger.tick(p, new StringBuilder());
            if (r == 0) {
                cavou = true;
                if (andar > 0) { // cavar vira o corpo e solta o passo: segue contra a corrente
                    Body.setRot(p, yaw, p.getXRot());
                    p.zza = andar;
                }
            } else {
                digger = null;
                if (r > 0) {
                    cavou = true;
                    minadas++;
                    quebradasAqui++;
                } else recomecos.merge(bloco.asLong(), 1, Integer::sum);
                bloco = null;
            }
        }
        semCavar = cavou ? 0 : semCavar + 1;
        if (semCavar > 100) acabarComAgua(p, corrente(p) ? "a corrente me tira do lugar" : "nao consigo cavar daqui");
    }

    private void acabarComAgua(ServerPlayer p, String porque) {
        if (digger != null) digger.cancel(p);
        digger = null;
        bloco = null;
        ClaudeCompanion.LOG.info("OBSIDIANA_COM_AGUA_FIM quebradas={} motivo={}", quebradasAqui, porque);
        // Nenhuma nesta agua: o mesmo lugar nao vai render; a proxima vez e em outra fonte.
        if (quebradasAqui == 0 && fonteDaAgua != null) tried.add(fonteDaAgua.asLong());
        wait = 0;
        fase = Fase.RECOLHER;
    }

    /** Sobe num bloco de entulho antes de jogar a agua: ela passa por baixo e nao o empurra. */
    private void subir(Bot b, ServerPlayer p) {
        Nav.St st = b.nav.state() == Nav.St.IDLE ? Nav.St.IDLE : b.nav.tick(p);
        if (st == Nav.St.WORKING && ++wait < 100) return;
        b.nav.stop(p);
        BlockPos em = p.blockPosition().below();
        if (posto != null && p.blockPosition().equals(posto.above()) && !poleiros.contains(em)) poleiros.add(em);
        else if (st != Nav.St.ARRIVED) modoPosto = 2;
        wait = 0;
        fase = Fase.JOGAR;
    }

    /** Com a agua de volta no balde: pega as que cairam. */
    private void juntar(Bot b, ServerPlayer p, int have) {
        if (mine == null) mine = new Actions.Collect(Vanilla.OBSIDIAN, 10);
        mine.ticks++;
        mine.tick(b, p);
        if (!mine.done() && ++wait < 300) return;
        mine.cleanup(b, p);
        mine = null;
        wait = 0;
        fase = Fase.DESMONTAR;
    }

    /** Tira os blocos que ele pos so para ficar fora da agua. Os que tapam lava ficam. */
    private void desmontar(Bot b, ServerPlayer p) {
        if (mine == null) {
            while (!poleiros.isEmpty() && (p.level().getBlockState(poleiros.get(0)).canBeReplaced() || Construcoes26.deOutro(p.level(), poleiros.get(0)))) poleiros.remove(0);
            if (poleiros.isEmpty()) {
                if (tem(p) < want) mineracao(b, p.level(), tem(p), 8);
                else fase = Fase.ESCOLHER; // o proximo tick termina
                return;
            }
            mine = new Actions.BreakAt(poleiros.remove(0)).noBuild();
        }
        mine.ticks++;
        mine.tick(b, p);
        if (!mine.done()) return;
        mine.cleanup(b, p);
        mine = null;
    }

    /** Celulas que eram lava quando esta tarefa jogou a agua. */
    private Set<Long> eramLava(Bot b) {
        Set<Long> t = b.tasks.eramLava(Body.tarefaAtual);
        return t == null ? minhas : t;
    }

    /**
     * Obsidiana que ele pode minerar: a que ele fez nesta tarefa, ou a de estrutura gerada pelo jogo (portal em ruinas)
     * sem portal aceso encostado. Qualquer outra e do jogador (decisao do Claude Code).
     */
    private boolean pode(Bot b, ServerLevel lvl, BlockPos q) {
        if (eramLava(b).contains(q.asLong())) return true;
        if (Construcoes26.registrado(lvl, q) || !naEstrutura(lvl, q)) return false;
        for (BlockPos v : BlockPos.betweenClosed(q.offset(-1, -1, -1), q.offset(1, 1, 1))) if (lvl.getBlockState(v).is(Blocks.NETHER_PORTAL)) return false;
        return true;
    }

    private boolean naEstrutura(ServerLevel lvl, BlockPos q) {
        return estrutura.computeIfAbsent(q.asLong(), k -> lvl.structureManager().getStructureWithPieceAt(q.immutable(), h -> true).isValid());
    }

    /** Bloco de estrutura gerada que o dono autorizou ao mandar ir aquela lava. Nunca bau, cama, porta nem construcao registrada. */
    private boolean daEstrutura(Bot b, ServerLevel lvl, BlockPos q) {
        if (alvo == null || fonte == null || fonte.distSqr(alvo) > 8 * 8 || !b.tasks.ordemDoDono(taskId)) return false;
        BlockState s = lvl.getBlockState(q);
        if (s.hasBlockEntity() || World.openable(s) || s.getBlock() instanceof net.minecraft.world.level.block.DoorBlock
                || s.is(net.minecraft.tags.BlockTags.BEDS) || Construcoes26.registrado(lvl, q)) return false;
        return naEstrutura(lvl, q);
    }

    /** O primeiro bloco nao natural na linha ate a fonte, para dizer o que impede. */
    private static String barreira(ServerPlayer p, ServerLevel lvl, BlockPos f) {
        World w = new World(lvl);
        Vec3 a = p.getEyePosition(), d = Vec3.atCenterOf(f).subtract(a);
        int n = (int) Math.min(400, d.length() * 4);
        for (int i = 1; i < n; i++) {
            BlockPos q = BlockPos.containing(a.add(d.scale(i / (double) n)));
            BlockState s = w.state(q);
            if (s == null || s.isAir() || !s.getFluidState().isEmpty() || w.natural(s) || s.getCollisionShape(lvl, q).isEmpty()) continue;
            return "; the way to the lava at " + Actions.fmt(f) + " is closed by " + Inv.id(s.getBlock()).replace("minecraft:", "") + " at " + Actions.fmt(q) + ", which I may not break";
        }
        return "";
    }

    private void escolher(Bot b, ServerPlayer p, ServerLevel lvl, int have) {
        if (!poleiros.isEmpty()) { // de uma vez em que a agua nao entrou, ou do fim do pedido
            fase = Fase.DESMONTAR;
            return;
        }
        if (lvl.environmentAttributes().getDimensionValue(net.minecraft.world.attribute.EnvironmentAttributes.WATER_EVAPORATES)) {
            fail("water evaporates here, obsidian cannot be made in this dimension. Do it in the Overworld");
            return;
        }
        // Obsidiana que ja existe por perto (de antes, ou de um portal em ruinas): minera primeiro.
        if (!procurouPronta) {
            procurouPronta = true;
            if (Inv.find(p, Vanilla.DIAMOND_PICK) >= 0 && Actions.findBlocks(p, s -> s.is(Blocks.OBSIDIAN), raioPronta, 4000, null).stream().anyMatch(q -> pode(b, lvl, q))) {
                mineracao(b, lvl, have, raioPronta);
                return;
            }
        }
        if (Inv.find(p, Vanilla.DIAMOND_PICK) < 0) {
            fail("no diamond pickaxe to mine obsidian (have " + have + " of " + want + ")");
            return;
        }
        if (Inv.find(p, st -> st.is(Items.WATER_BUCKET)) < 0) {
            fail("no water bucket (have " + have + " of " + want + " obsidian)");
            return;
        }
        if (Inv.freeSlots(p) == 0 && Inv.count(p, Vanilla.OBSIDIAN) % 64 == 0) {
            fail("inventory full, have " + have + " of " + want + " obsidian");
            return;
        }
        if (alvo != null && !foiAoAlvo && alvo.distSqr(p.blockPosition()) > 24 * 24) {
            b.nav.go(PathSearch.near(alvo.getX() + 0.5, alvo.getY(), alvo.getZ() + 0.5, 16), true);
            b.nav.evitar(FugaLava.evita(comAlcance(p, new World(lvl), alvo), 2));
            fase = Fase.IR_ALVO;
            return;
        }
        if (baldes >= MAX_BALDES) {
            fail("poured " + baldes + " times and still have only " + have + " of " + want + " obsidian");
            return;
        }
        World w = new World(lvl);
        LavaRegra.Mundo m = mundo(w);
        BlockPos c = p.blockPosition();
        List<BlockPos> fontes = Actions.findBlocks(p, s -> World.isLava(s) && s.getFluidState().isSource(), RAIO, 4000, tried);
        BlockPos melhor = null;
        List<Pos> via = List.of();
        double nota = Double.MAX_VALUE;
        if (alvo != null) fontes.removeIf(f -> f.distSqr(alvo) > 8 * 8);
        for (BlockPos f : fontes) { // da mais perto para a mais longe
            double d = Math.sqrt(f.distSqr(c));
            if (d >= nota) break;
            fonte = f;
            if (b.fugaLava.mortesEm(lvl, f) > 1) continue;
            double n = d + (b.fugaLava.mortesEm(lvl, f) > 0 ? 1e6 : 0) + (!faces(w, m, f).isEmpty() ? 0 : !aberturas(b, w, m, f).isEmpty() ? 10 : 1e9);
            if (n < nota && n < 1e8) {
                nota = n;
                melhor = f;
            }
        }
        // Lava escorrendo sempre vem de uma fonte: segue o fluxo, mesmo que ela fique fora do raio.
        Set<Long> vistas = new HashSet<>();
        for (BlockPos q : Actions.findBlocks(p, s -> World.isLava(s) && !s.getFluidState().isSource(), RAIO, 96, null)) {
            List<Pos> l = LavaRegra.seguir(m, q.getX(), q.getY(), q.getZ(), 256);
            if (l.isEmpty()) continue;
            BlockPos f = bp(l.get(l.size() - 1));
            // Lava indicada pelo dono: vale a fonte perto dela, ou a que alimenta a lava daquele ponto.
            if (tried.contains(f.asLong()) || alvo != null && f.distSqr(alvo) > 8 * 8 && l.stream().noneMatch(k -> bp(k).distSqr(alvo) <= 4)) continue;
            if (f.equals(melhor)) {
                if (l.size() > via.size()) via = l;
                continue;
            }
            if (!vistas.add(f.asLong())) continue;
            fonte = f;
            if (b.fugaLava.mortesEm(lvl, f) > 1) continue;
            double n = Math.sqrt(f.distSqr(c)) + (b.fugaLava.mortesEm(lvl, f) > 0 ? 1e6 : 0) + (!faces(w, m, f).isEmpty() ? 0 : !aberturas(b, w, m, f).isEmpty() ? 10 : 1e9);
            if (n < nota && n < 1e8) {
                nota = n;
                melhor = f;
                via = l;
            }
        }
        fonte = null;
        if (melhor == null) {
            fail((alvo != null ? "no lava source I can use at " + Actions.fmt(alvo) : fontes.isEmpty() && tried.isEmpty() ? "no lava within " + RAIO + " blocks" : "no lava source I can reach within " + RAIO + " blocks")
                    + " (have " + have + " of " + want + " obsidian)" + impede + ". Explore to find other lava, caves around y 10 and below have many lava lakes, then call this again");
            return;
        }
        fonte = melhor;
        caminho = via;
        cortes = 0;
        nivel = 2;
        modoPosto = 0;
        recuosAqui = 0;
        cauteloso = b.fugaLava.mortesEm(lvl, fonte) > 0;
        faces = faces(w, m, fonte);
        abrir = null;
        ClaudeCompanion.LOG.info("OBSIDIANA_FONTE {} seguiu={} aberta={}{}", Actions.fmt(fonte), caminho.size(), !faces.isEmpty(), cauteloso ? " ja_morreu_aqui" : "");
        if (!avisou) { // avisa o risco e faz (ordem do dono nao e recusada por ser dificil)
            avisou = true;
            b.say("Vou fazer obsidiana na lava em " + Actions.fmt(fonte) + ". Mexer com lava tem risco, então paro onde ela não alcança.");
        }
        if (cauteloso && !caminho.isEmpty() && comecarCorte(b, p, lvl)) return;
        irAte(b, lvl);
    }

    /** Onde clicar para a agua cair ao lado ou em cima da fonte. */
    private static List<Face> faces(World w, LavaRegra.Mundo m, BlockPos f) {
        List<Face> r = new ArrayList<>();
        for (Pos c : LavaRegra.ondeAgua(m, f.getX(), f.getY(), f.getZ())) if (m.vazia(c.x(), c.y(), c.z())) apoios(w, bp(c), r);
        return r;
    }

    private static void apoios(World w, BlockPos cel, List<Face> r) {
        for (Direction d : Direction.values()) {
            BlockPos a = cel.relative(d);
            BlockState s = w.state(a);
            // Clicar num bloco que abre (bau, porta) usaria o bloco em vez de jogar a agua.
            if (s == null || s.canBeReplaced() || !s.getFluidState().isEmpty() || s.hasBlockEntity() || World.openable(s)
                    || !s.isFaceSturdy(w.level, a, d.getOpposite())) continue;
            r.add(new Face(cel, a, d.getOpposite()));
        }
    }

    /** Fonte fechada: blocos naturais ao lado ou em cima dela que ele pode abrir para a agua entrar. */
    private List<BlockPos> aberturas(Bot b, World w, LavaRegra.Mundo m, BlockPos f) {
        List<BlockPos> r = new ArrayList<>();
        for (Pos c : LavaRegra.ondeAgua(m, f.getX(), f.getY(), f.getZ())) {
            BlockState s = w.state(c.x(), c.y(), c.z());
            if (s == null || s.canBeReplaced() || !s.getFluidState().isEmpty()) continue;
            BlockPos q = bp(c);
            boolean pode = (w.natural(s) || postos.contains(q.asLong()) || daEstrutura(b, w.level, q)) && !s.hasBlockEntity() && s.getDestroySpeed(w.level, q) >= 0
                    && !w.fallingAbove(c.x(), c.y(), c.z()) && !(s.getBlock() instanceof net.minecraft.world.level.block.FallingBlock);
            if (pode) r.add(q);
            else impede = "; the way to the lava at " + Actions.fmt(f) + " is closed by " + Inv.id(s.getBlock()).replace("minecraft:", "") + " at " + Actions.fmt(q) + ", which I may not break";
        }
        return r;
    }

    /** Ponto do olho ate uma face, desviando do que estiver na frente; null se nenhuma mira acerta. */
    private static Vec3 mira(ServerPlayer p, Vec3 olho, Face f) {
        Vec3 c = Vec3.atCenterOf(f.apoio()).add(f.face().getStepX() * 0.5, f.face().getStepY() * 0.5, f.face().getStepZ() * 0.5);
        if (olho.distanceToSqr(c) > ALCANCE * ALCANCE) return null;
        double[][] pts = {{0, 0}, {0.35, 0.35}, {-0.35, 0.35}, {0.35, -0.35}, {-0.35, -0.35}};
        for (double[] a : pts) {
            Vec3 t = switch (f.face().getAxis()) {
                case X -> c.add(0, a[0], a[1]);
                case Y -> c.add(a[0], 0, a[1]);
                default -> c.add(a[0], a[1], 0);
            };
            BlockHitResult h = raio(p, olho, t, ClipContext.Fluid.NONE);
            if (h.getType() == HitResult.Type.BLOCK && h.getBlockPos().equals(f.apoio()) && h.getDirection() == f.face()) return t;
        }
        return null;
    }

    private static BlockHitResult raio(ServerPlayer p, Vec3 olho, Vec3 alvo, ClipContext.Fluid fl) {
        return p.level().clip(new ClipContext(olho, olho.add(alvo.subtract(olho).normalize().scale(4.5)), ClipContext.Block.OUTLINE, fl, p));
    }

    /** Pisa em chao firme, onde a lava nao escorre. */
    private static boolean firme(World w, LavaRegra.Mundo m, int x, int y, int z) {
        return w.floor(x, y - 1, z) && LavaRegra.segura(m, x, y, z);
    }

    private void irAte(Bot b, ServerLevel lvl) {
        World w = new World(lvl);
        LavaRegra.Mundo m = mundo(w);
        ServerPlayer p = b.player();
        final BlockPos f = fonte;
        faces = faces(w, m, f);
        final List<Face> fs = faces;
        final Set<Long> ab = new HashSet<>();
        if (fs.isEmpty()) for (BlockPos q : aberturas(b, w, m, f)) ab.add(q.asLong());
        if (p == null || fs.isEmpty() && ab.isEmpty()) {
            desiste("closed in");
            return;
        }
        abrir = null;
        wait = 0;
        final LavaRegra.Mundo m2 = comAlcance(p, w, f);
        molha = new java.util.HashMap<>();
        for (Face q : fs) molha.computeIfAbsent(q.celula().asLong(), k -> molhadas(m, q.celula()));
        modoPosto = fs.isEmpty() ? 2 : Math.max(modoPosto, modoDePosto(p, w, m2, fs));
        final int modo = modoPosto;
        b.nav.go(new PathSearch.Goal() {
            @Override public boolean reached(int x, int y, int z) {
                if (Math.abs(x - f.getX()) > 6 || Math.abs(y - f.getY()) > 6 || Math.abs(z - f.getZ()) > 6 || !firme(w, m2, x, y, z)) return false;
                if (fs.isEmpty()) return abertura(ab, x, y, z) != null;
                return serve(p, w, fs, modo, x, y, z);
            }

            @Override public double h(int x, int y, int z) {
                double dx = x - f.getX(), dy = y - f.getY(), dz = z - f.getZ();
                return Math.max(0, Math.sqrt(dx * dx + dy * dy + dz * dz) - 4);
            }

            @Override public double[] target() {
                return new double[]{f.getX() + 0.5, f.getY(), f.getZ() + 0.5};
            }
        }, q -> postos.contains(q.asLong()) || daEstrutura(b, lvl, q));
        b.nav.evitar(FugaLava.evita(m2, nivel));
        fase = Fase.IR;
    }

    /** Celulas que a agua posta ali alcanca (7 blocos no plano); a lava parada conta como chao, porque vira obsidiana. */
    private static Set<Pos> molhadas(LavaRegra.Mundo m, BlockPos a) {
        Pos p = new Pos(a.getX(), a.getY(), a.getZ());
        LavaRegra.Mundo so = new LavaRegra.Mundo() {
            @Override public int lava(int x, int y, int z) {
                return x == p.x() && y == p.y() && z == p.z() ? LavaRegra.FONTE : LavaRegra.NADA;
            }

            @Override public boolean vazia(int x, int y, int z) {
                return m.lava(x, y, z) == LavaRegra.NADA && m.vazia(x, y, z);
            }
        };
        return LavaRegra.alcance(so, List.of(p), 1, 600);
    }

    /** O ponto serve para jogar a agua numa das faces, no modo dado. */
    private boolean serve(ServerPlayer p, World w, List<Face> fs, int modo, int x, int y, int z) {
        int sobe = modo == 1 ? 1 : 0;
        if (sobe == 1 && !w.passable(x, y + 2, z)) return false;
        Vec3 olho = new Vec3(x + 0.5, y + sobe + 1.62, z + 0.5);
        // Perto o bastante para minerar a propria fonte dali, com a agua no chao, sem sair do lugar.
        if (modo < 2 && olho.distanceTo(Vec3.atCenterOf(fonte)) > 4.2) return false;
        for (Face q : fs) {
            if (ocupa(q.celula(), x, y + sobe, z) || sobe == 1 && ocupa(q.celula(), x, y, z)) continue;
            Set<Pos> mol = molha.getOrDefault(q.celula().asLong(), Set.of());
            if (modo < 2 && (mol.contains(new Pos(x, y + sobe, z)) || mol.contains(new Pos(x, y + sobe + 1, z)))) continue;
            if (mira(p, olho, q) != null) return true;
        }
        return false;
    }

    /** Ha ponto seco perto da fonte? Senao, em cima de um bloco de entulho; sem entulho, onde der. */
    private int modoDePosto(ServerPlayer p, World w, LavaRegra.Mundo m2, List<Face> fs) {
        for (int modo = 0; modo <= 1; modo++) {
            if (modo == 1 && Inv.find(p, Inv.entulhoLivre(p)) < 0) break;
            for (BlockPos q : BlockPos.betweenClosed(fonte.offset(-5, -3, -5), fonte.offset(5, 5, 5)))
                if (firme(w, m2, q.getX(), q.getY(), q.getZ()) && w.standable(q.getX(), q.getY(), q.getZ()) && serve(p, w, fs, modo, q.getX(), q.getY(), q.getZ())) return modo;
        }
        return 2;
    }

    private static boolean ocupa(BlockPos c, int x, int y, int z) {
        return c.getX() == x && c.getZ() == z && (c.getY() == y || c.getY() == y + 1);
    }

    /** O bloco a abrir encostado no corpo, na altura dos pes ou da cabeca. */
    private static BlockPos abertura(Set<Long> ab, int x, int y, int z) {
        for (int dy = 0; dy <= 1; dy++) for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos q = new BlockPos(x + d.getStepX(), y + dy, z + d.getStepZ());
            if (ab.contains(q.asLong())) return q;
        }
        return null;
    }

    private void ir(Bot b, ServerPlayer p, ServerLevel lvl) {
        if (b.nav.state() == Nav.St.IDLE) { // um reflexo parou a caminhada
            irAte(b, lvl);
            return;
        }
        Nav.St st = b.nav.tick(p);
        if (st == Nav.St.WORKING) return;
        if (st == Nav.St.FAILED) {
            if (!faces.isEmpty() && modoPosto < 2) { // o ponto seco nao tem caminho: aceita o proximo modo
                modoPosto++;
                irAte(b, lvl);
                return;
            }
            if (!caminho.isEmpty() && cortes < 6 && comecarCorte(b, p, lvl)) return;
            if (maisPerto(b, lvl)) return;
            if (impede.isEmpty()) impede = barreira(p, lvl, fonte);
            desiste(b.nav.error);
            return;
        }
        b.nav.stop(p);
        World w = new World(lvl);
        LavaRegra.Mundo m = mundo(w);
        if (World.isLava(lvl.getBlockState(fonte)) && lvl.getFluidState(fonte).isSource()) {
            faces = faces(w, m, fonte);
            for (Face q : faces) molha.computeIfAbsent(q.celula().asLong(), k -> molhadas(m, q.celula()));
            wait = 0;
            if (!faces.isEmpty()) {
                posto = p.blockPosition();
                fase = Fase.JOGAR;
                if (modoPosto == 1) {
                    final BlockPos em = posto.above();
                    b.nav.go(new PathSearch.Goal() {
                        @Override public boolean reached(int x, int y, int z) {
                            return x == em.getX() && y == em.getY() && z == em.getZ();
                        }

                        @Override public double h(int x, int y, int z) {
                            return Math.abs(x - em.getX()) + Math.abs(y - em.getY()) + Math.abs(z - em.getZ());
                        }
                    }, true);
                    fase = Fase.SUBIR;
                }
                return;
            }
            Set<Long> ab = new HashSet<>();
            for (BlockPos q : aberturas(b, w, m, fonte)) ab.add(q.asLong());
            BlockPos at = p.blockPosition();
            abrir = abertura(ab, at.getX(), at.getY(), at.getZ());
            if (abrir != null) {
                digger = new Body.Digger(abrir);
                fase = Fase.ABRIR;
                return;
            }
        }
        desiste("the lava changed on the way");
    }

    /** Sem caminho longe da lava e sem fluxo para tapar: aceita passar ao lado dela, nunca por onde ela vai chegar. */
    private boolean maisPerto(Bot b, ServerLevel lvl) {
        if (nivel < 2 || cauteloso) return false;
        nivel = 1;
        modoPosto = 0;
        ClaudeCompanion.LOG.info("OBSIDIANA_BEIRA fonte={}: sem caminho longe da lava, passo ao lado", Actions.fmt(fonte));
        irAte(b, lvl);
        return true;
    }

    private void abrir(Bot b, ServerPlayer p, ServerLevel lvl) {
        if (digger == null) {
            irAte(b, lvl);
            return;
        }
        if (Inv.find(p, st -> st.is(Items.WATER_BUCKET)) < 0) { // nunca abre a lava sem a agua na mao
            digger.cancel(p);
            fail("no water bucket, I did not open the lava at " + Actions.fmt(fonte));
            return;
        }
        if (Inv.find(p, Inv.colocavel(p)) < 0) { // nem sem um bloco para fechar de novo
            digger.cancel(p);
            digger = null;
            impede = "; I need a spare block like cobblestone to close the hole if the water does not go in";
            desiste("no block to close the hole again");
            return;
        }
        StringBuilder why = new StringBuilder();
        int r = digger.tick(p, why);
        if (r == 0) return;
        digger = null;
        if (r < 0) {
            desiste(why.toString());
            return;
        }
        b.fugaLava.calma(b.tickCount + 24); // a lava encosta de proposito ate a agua entrar ou o bloco voltar
        faces = new ArrayList<>();
        apoios(new World(lvl), abrir, faces);
        wait = 0;
        fase = Fase.JOGAR;
        jogar(b, p, lvl); // no mesmo tick: a lava ainda nem comecou a andar
    }

    private void jogar(Bot b, ServerPlayer p, ServerLevel lvl) {
        Vec3 olho = p.getEyePosition();
        BlockPos aqui = p.blockPosition();
        List<Face> ordem = new ArrayList<>(faces);
        ordem.sort(java.util.Comparator.comparingInt(f -> molha.getOrDefault(f.celula().asLong(), Set.of()).contains(new Pos(aqui.getX(), aqui.getY(), aqui.getZ())) ? 1 : 0));
        if (wait <= TICKS_PARA_JOGAR && Inv.hold(p, st -> st.is(Items.WATER_BUCKET))) for (Face f : ordem) {
            Vec3 t = mira(p, olho, f);
            if (t == null || p.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(f.celula()))) continue;
            Body.lookAt(p, t);
            // A agua anda ate 7 blocos para os lados e desce: a lava de agora que virar obsidiana e obra desta tarefa.
            Set<Long> era = new HashSet<>();
            BlockPos cel = f.celula();
            for (BlockPos q : BlockPos.betweenClosed(cel.offset(-9, -16, -9), cel.offset(9, 1, 9)))
                if (lvl.getFluidState(q).is(FluidTags.LAVA) && lvl.getFluidState(q).isSource()) era.add(q.asLong());
            p.gameMode.useItem(p, lvl, p.getMainHandItem(), InteractionHand.MAIN_HAND);
            if (p.getMainHandItem().is(Items.WATER_BUCKET)) continue;
            eramLava(b).addAll(era);
            agua = f.celula();
            posto = p.blockPosition();
            fonteDaAgua = fonte;
            baldes++;
            wait = 0;
            fase = Fase.ESPERAR;
            ClaudeCompanion.LOG.info("OBSIDIANA_AGUA {} fonte={} balde={} de={} posto={}", Actions.fmt(agua), Actions.fmt(fonte), baldes, Actions.fmt(posto),
                    abrir != null ? "abertura" : modoPosto == 0 ? "seco" : modoPosto == 1 ? "poleiro" : "molhado");
            return;
        }
        if (++wait <= TICKS_PARA_JOGAR) return;
        // Abriu e a agua nao entrou: fecha antes de a lava sair (30 ticks); se nao der, sai de perto.
        if (abrir != null && lvl.getBlockState(abrir).canBeReplaced() && !tapar(p, abrir)) {
            if (wait < TICKS_PARA_JOGAR + 8) return;
            ClaudeCompanion.LOG.info("OBSIDIANA_NAO_TAPOU {} fonte={}, me afasto", Actions.fmt(abrir), Actions.fmt(fonte));
            b.nav.go(PathSearch.away(abrir.getX() + 0.5, abrir.getY(), abrir.getZ() + 0.5, 8), false);
            wait = 0;
            fase = Fase.AFASTAR;
            return;
        }
        desiste("could not pour the water");
    }

    private boolean tapar(ServerPlayer p, BlockPos q) {
        if (Body.eyeDist(p, q) > 4.5 || !Inv.hold(p, Inv.entulhoLivre(p)) && !Inv.hold(p, Inv.colocavel(p))) return false;
        String err = Body.place(p, q);
        if (err == null) postos.add(q.asLong());
        return err == null;
    }

    private void recolher(Bot b, ServerPlayer p, ServerLevel lvl) {
        if (Inv.find(p, st -> st.is(Items.WATER_BUCKET)) >= 0 && (agua == null || !lvl.getFluidState(agua).is(FluidTags.WATER))) {
            depoisDaAgua(b, p);
            return;
        }
        BlockPos src = agua != null && lvl.getFluidState(agua).is(FluidTags.WATER) && lvl.getFluidState(agua).isSource() ? agua : fonteDeAgua(lvl, p.blockPosition(), 24);
        if (src == null || ++wait > 400) {
            String onde = agua == null ? "" : " near " + Actions.fmt(agua);
            if (src == null) agua = null; // senao, o cleanup passa a agua para o reflexo buscar
            fail("could not take the water back" + onde + (src == null ? ", it is gone and there is no other water within 24 blocks to fill the bucket" : ""));
            return;
        }
        Vec3 t = miraAgua(p, p.getEyePosition(), src);
        if (t != null) {
            b.nav.stop(p);
            if (!Inv.hold(p, st -> st.is(Items.BUCKET))) {
                agua = null;
                fail("no empty bucket to take the water back");
                return;
            }
            Body.lookAt(p, t);
            int antes = Inv.count(p, st -> st.is(Items.WATER_BUCKET));
            p.gameMode.useItem(p, lvl, p.getMainHandItem(), InteractionHand.MAIN_HAND);
            if (Inv.count(p, st -> st.is(Items.WATER_BUCKET)) > antes) depoisDaAgua(b, p);
            return;
        }
        if (b.nav.state() != Nav.St.WORKING) {
            if (wait % 20 != 1) return; // sem caminho agora: nao procura de novo a cada tick
            final BlockPos a = src;
            World w = new World(lvl);
            LavaRegra.Mundo m = mundo(w);
            PathSearch.Goal perto = PathSearch.near(a.getX() + 0.5, a.getY() + 1, a.getZ() + 0.5, 4);
            b.nav.go(new PathSearch.Goal() {
                @Override public boolean reached(int x, int y, int z) {
                    return perto.reached(x, y, z) && firme(w, m, x, y, z) && miraAgua(p, new Vec3(x + 0.5, y + 1.62, z + 0.5), a) != null;
                }

                @Override public double h(int x, int y, int z) {
                    return perto.h(x, y, z);
                }
            }, false);
        }
        if (b.nav.tick(p) != Nav.St.WORKING) b.nav.stop(p);
    }

    private void depoisDaAgua(Bot b, ServerPlayer p) {
        ClaudeCompanion.LOG.info("OBSIDIANA_AGUA_RECOLHIDA {}", agua == null ? "" : Actions.fmt(agua));
        agua = null;
        b.nav.stop(p);
        wait = 0;
        // As quebradas com a agua no chao boiaram; o poleiro sai depois de junta-las.
        fase = quebradasAqui > 0 ? Fase.JUNTAR : Fase.DESMONTAR;
        quebradasAqui = 0;
    }

    private void mineracao(Bot b, ServerLevel lvl, int have, int raio) {
        fonte = null;
        mine = new Actions.Mine(s -> s.is(Blocks.OBSIDIAN), "obsidian", Math.max(1, want - have), raio, false)
                .so(q -> pode(b, lvl, q) && !new World(lvl).touchesLava(q.getX(), q.getY(), q.getZ()));
        fase = Fase.MINERAR;
    }

    private void fecharMina(Bot b, ServerPlayer p) {
        if (mine == null) return;
        mine.cleanup(b, p);
        if (mine instanceof Actions.Mine) minadas += mine.unidades();
        mine = null;
    }

    private void minerar(Bot b, ServerPlayer p) {
        if (mine == null) {
            fase = Fase.ESCOLHER;
            return;
        }
        mine.ticks++;
        mine.tick(b, p);
        if (!mine.done()) return;
        ClaudeCompanion.LOG.info("OBSIDIANA_MINERADA tem={} de {} ({})", tem(p), want, mine.result());
        fecharMina(b, p);
        fase = Fase.ESCOLHER;
        wait = 0;
    }

    /** A lava que escorre fecha o caminho: vai ate um ponto seguro de onde alcanca o fluxo e tapa com entulho. */
    private boolean comecarCorte(Bot b, ServerPlayer p, ServerLevel lvl) {
        if (Inv.find(p, Inv.entulhoLivre(p)) < 0) {
            impede = "; flowing lava closes the way to " + Actions.fmt(fonte) + " and I have no spare cobblestone or dirt to block it";
            return false;
        }
        World w = new World(lvl);
        LavaRegra.Mundo m = mundo(w);
        final List<Pos> fluxo = LavaRegra.ondeCortar(m, caminho);
        if (fluxo.isEmpty()) return false;
        final BlockPos f = fonte;
        final LavaRegra.Mundo m2 = comAlcance(p, w, f);
        b.nav.go(new PathSearch.Goal() {
            @Override public boolean reached(int x, int y, int z) {
                return firme(w, m2, x, y, z) && corte(w, fluxo, new Vec3(x + 0.5, y + 1.62, z + 0.5)) != null;
            }

            @Override public double h(int x, int y, int z) {
                double dx = x - f.getX(), dy = y - f.getY(), dz = z - f.getZ();
                return Math.max(0, Math.sqrt(dx * dx + dy * dy + dz * dz) - fluxo.size() - 4);
            }
        }, true);
        b.nav.evitar(FugaLava.evita(m2, 2));
        cortes++;
        fase = Fase.CORTAR_IR;
        return true;
    }

    /** O trecho mais perto da fonte ao alcance, com um bloco firme ao lado para apoiar o entulho. */
    private static BlockPos corte(World w, List<Pos> fluxo, Vec3 olho) {
        for (Pos c : fluxo) {
            BlockPos q = bp(c);
            if (olho.distanceToSqr(Vec3.atCenterOf(q)) > 4.0 * 4.0) continue;
            for (Direction d : Direction.values()) {
                BlockState s = w.state(q.relative(d));
                if (s != null && !s.canBeReplaced() && s.getFluidState().isEmpty() && !s.getCollisionShape(w.level, q.relative(d)).isEmpty()) return q;
            }
        }
        return null;
    }

    private void cortar(Bot b, ServerPlayer p, ServerLevel lvl) {
        Nav.St st = b.nav.tick(p);
        if (st == Nav.St.WORKING) return;
        String erro = b.nav.error;
        b.nav.stop(p);
        if (st != Nav.St.ARRIVED) {
            if (st == Nav.St.IDLE && cortes < 6 && comecarCorte(b, p, lvl)) return; // um reflexo parou a caminhada
            if (maisPerto(b, lvl)) return;
            desiste("flowing lava closes the way" + (erro == null ? "" : ", " + erro));
            return;
        }
        World w = new World(lvl);
        BlockPos q = corte(w, LavaRegra.ondeCortar(mundo(w), caminho), p.getEyePosition());
        if (q == null || !tapar(p, q)) {
            desiste("could not block the flowing lava");
            return;
        }
        ClaudeCompanion.LOG.info("OBSIDIANA_CORTE fluxo tapado em {} fonte={} vez={}", Actions.fmt(q), Actions.fmt(fonte), cortes);
        wait = fluxoParado = 0;
        fluxoAntes = Integer.MAX_VALUE;
        fase = Fase.SECAR;
    }

    private void desiste(String porque) {
        ClaudeCompanion.LOG.info("OBSIDIANA_DESISTE fonte={} motivo={}", fonte == null ? "" : Actions.fmt(fonte), porque);
        if (fonte != null) tried.add(fonte.asLong());
        fonte = null;
        abrir = null;
        fase = Fase.ESCOLHER;
        if (tried.size() > 24) fail("tried " + tried.size() + " lava sources and could not use them, the last one: " + porque + impede);
    }

    /** Mira que acerta essa agua primeiro, nunca a lava na frente dela. */
    static Vec3 miraAgua(ServerPlayer p, Vec3 olho, BlockPos a) {
        double[] k = {0.5, 0.15, 0.85};
        for (double y : k) for (double x : k) for (double z : k) {
            Vec3 t = new Vec3(a.getX() + x, a.getY() + y, a.getZ() + z);
            if (olho.distanceToSqr(t) > 4.5 * 4.5) continue;
            BlockHitResult h = raio(p, olho, t, ClipContext.Fluid.SOURCE_ONLY);
            if (h.getType() == HitResult.Type.BLOCK && h.getBlockPos().equals(a)) return t;
        }
        return null;
    }

    /** Agua parada mais perto: serve para encher o balde. */
    private static BlockPos fonteDeAgua(ServerLevel lvl, BlockPos c, int r) {
        BlockPos best = null;
        double bd = Double.MAX_VALUE;
        for (BlockPos q : BlockPos.betweenClosed(c.offset(-r, -8, -r), c.offset(r, 8, r))) {
            var f = lvl.getFluidState(q);
            if (!f.is(FluidTags.WATER) || !f.isSource()) continue;
            double d = q.distSqr(c);
            if (d < bd) {
                bd = d;
                best = q.immutable();
            }
        }
        return best;
    }

    @Override
    void cleanup(Bot b, ServerPlayer p) {
        if (digger != null && p != null) digger.cancel(p);
        if (mine != null) mine.cleanup(b, p);
        // Erro, pausa ou troca de tarefa: a agua volta ao balde agora, ou o reflexo vai busca-la.
        if (agua != null && p != null && p.isAlive()) {
            Vec3 t = p.level().getFluidState(agua).is(FluidTags.WATER) ? miraAgua(p, p.getEyePosition(), agua) : null;
            if (t != null && Inv.hold(p, st -> st.is(Items.BUCKET))) {
                Body.lookAt(p, t);
                p.gameMode.useItem(p, p.level(), p.getMainHandItem(), InteractionHand.MAIN_HAND);
            }
            boolean ficou = p.level().getFluidState(agua).is(FluidTags.WATER) && p.level().getFluidState(agua).isSource();
            ClaudeCompanion.LOG.info(ficou ? "OBSIDIANA_AGUA_FICOU {}: busco em seguida" : "OBSIDIANA_AGUA_RECOLHIDA {}", Actions.fmt(agua));
            if (ficou) b.fugaLava.guardarAgua(b, agua);
            agua = null;
            procurouPronta = false; // a obsidiana feita ainda esta la
        }
        b.fugaLava.fonte = "";
        b.nav.stop(p);
    }
}
