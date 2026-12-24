package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.List;

import com.kxinha.claudecompanion.Config;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;

/** Finds a path with PathSearch and walks it, digging and opening doors on the way. */
final class Nav {
    enum St { IDLE, WORKING, ARRIVED, FAILED }

    /** Most cells searched in a tick, and the time all the searches of a tick have together. */
    private static final int BUDGET = 2500;
    private static final long TEMPO_BUSCA = 15_000_000;
    /** System.nanoTime() at which this tick's searches stop. */
    private long prazo;

    private PathSearch.Goal goal;
    private boolean dig;
    private PathSearch search;
    private List<PathSearch.Step> path = List.of();
    private boolean partial;
    private int idx;
    private BlockPos startPos;
    /** Notes the routes it takes and what changed ahead of it. */
    Registro registro;
    private Body.Digger digger;
    private int partialHops;
    private int hopsNoGain;
    private double bestH;
    /** Ticks walking to the cell at idx. */
    private int noPasso;
    private int doorWait;
    private int placeWait;
    private int placeFails;
    /** A door it opened on the way, closed again behind it like a player would (keeps mobs out of houses). */
    private BlockPos openedDoor;
    private St state = St.IDLE;
    String error = "";

    St state() {
        return state;
    }

    private int[] naMao = {};
    private double[] ticksNaMao = {};

    /** Blocks what is left of the route digs by hand although they ask for a tool, and the ticks they take: {0, 0} when there are none. */
    double[] naMao() {
        int n = naMao.length;
        if (state != St.WORKING || path.isEmpty() || n == 0 || idx >= n) return new double[2];
        int antes = idx == 0 ? 0 : naMao[idx - 1];
        return new double[]{naMao[n - 1] - antes, ticksNaMao[n - 1] - (idx == 0 ? 0 : ticksNaMao[idx - 1])};
    }

    /** What is left of the route: steps, and levels it drops without a ladder or water, to be climbed again on the way back. */
    int[] falta() {
        int niveis = 0;
        if (state != St.WORKING) return new int[2];
        for (int i = Math.max(1, idx); i < Math.min(path.size(), era.length); i++) {
            int d = path.get(i - 1).y() - path.get(i).y();
            if (d >= 2 && (era[i] & (AGUA | ESCADA)) == 0) niveis += d - 1;
        }
        return new int[]{Math.max(0, path.size() - idx), niveis};
    }

    /** The block the route leads to (reach, reachAny): on arrival the one it can hit, on failure the one it was going to. */
    BlockPos alvo;

    /** Blocks it pillared up on or bridged with along paths, so a job can take its scaffolding down afterwards. Cleared by whoever tracks it. */
    final List<BlockPos> pillared = new java.util.ArrayList<>();

    /** This search may put down only free junk (picking up a drop: never spend a task's material on it). */
    private boolean semProtegido;
    private java.util.UUID pegarItem;
    private int pegarChegou;
    private boolean pegarPerto;

    /**
     * Walks to pick up an item: within 1.3 blocks, never spending a task's material on the way (putting down a
     * protected block to pick up one item of it gives nothing back). If it arrived and the item is still there after
     * 10 ticks (pickup delay, half a block up or down), it goes closer (0.6). Called every tick while chasing.
     */
    void pegar(ServerPlayer p, net.minecraft.world.entity.item.ItemEntity it, boolean allowDig) {
        if (!it.getUUID().equals(pegarItem)) {
            pegarItem = it.getUUID();
            pegarChegou = 0;
            pegarPerto = false;
        } else if (state == St.ARRIVED && !pegarPerto && ++pegarChegou >= 10) {
            pegarPerto = true;
        } else if (state == St.WORKING) {
            return;
        }
        if (preso(p, it, allowDig)) {
            go(PathSearch.pegar(it.getX(), it.getY(), it.getZ()), allowDig);
            error = "no way to it from here, tried before";
            state = St.FAILED;
            return;
        }
        go(pegarPerto ? PathSearch.near(it.getX(), it.getY(), it.getZ(), 0.6) : PathSearch.pegar(it.getX(), it.getY(), it.getZ()), allowDig);
        semProtegido = true;
        pegarOnde = it.blockPosition();
    }

    /** Where the item of this trip lies; null on any other trip. */
    private BlockPos pegarOnde;

    /** An item it found no way to: where it lay, among which blocks, where it tried from, the free blocks it had and whether it could dig. */
    private record Preso(BlockPos onde, int lugar, BlockPos de, int livres, boolean dig) {}

    private final java.util.Map<java.util.UUID, Preso> presos = new java.util.LinkedHashMap<>();
    /** Cells searched for a way to an item: mining one more costs less than looking any further. */
    private static final int NOS_ITEM = 6000;

    private static int emVolta(World w, BlockPos c) {
        int h = 1;
        for (BlockPos b : BlockPos.betweenClosed(c.offset(-1, -2, -1), c.offset(1, 1, 1))) {
            BlockState s = w.state(b);
            h = 31 * h + (s == null ? 0 : s.getBlock().hashCode());
        }
        return h;
    }

    /** Free blocks in the bag and the answers of preso, worked out once a tick. */
    private int livresAgora;
    private long presoEm = Long.MIN_VALUE;
    private final java.util.Map<java.util.UUID, Boolean> presoAgora = new java.util.HashMap<>();

    /**
     * It already found no way to this item, and nothing that matters changed since: not the item, the blocks around it,
     * the place it tries from (4 blocks aside or 2 up or down), having more blocks to climb with, or being allowed to dig.
     */
    boolean preso(ServerPlayer p, net.minecraft.world.entity.item.ItemEntity it, boolean allowDig) {
        Preso a = presos.get(it.getUUID());
        if (a == null || allowDig && !a.dig || !a.onde.equals(it.blockPosition())) return false;
        BlockPos b = p.blockPosition();
        if (Math.abs(b.getY() - a.de.getY()) >= 2 || Math.hypot(b.getX() - a.de.getX(), b.getZ() - a.de.getZ()) >= 4) return false;
        long t = p.level().getGameTime();
        if (t != presoEm) {
            presoEm = t;
            presoAgora.clear();
            livresAgora = Inv.count(p, Inv.entulhoLivre(p));
        }
        return a.livres >= livresAgora && presoAgora.computeIfAbsent(it.getUUID(), k -> a.lugar == emVolta(new World(p.level()), a.onde));
    }

    private void prende(ServerPlayer p, World w) {
        presos.remove(pegarItem);
        presos.put(pegarItem, new Preso(pegarOnde, emVolta(w, pegarOnde), startPos, Inv.count(p, Inv.entulhoLivre(p)), dig));
        presoAgora.remove(pegarItem);
        if (presos.size() > 64) presos.remove(presos.keySet().iterator().next());
    }

    /** Same, and these blocks may be dug although they are not natural ground. Only for this trip. */
    void go(PathSearch.Goal g, java.util.function.Predicate<BlockPos> podeCavar) {
        go(g, true);
        liberado = podeCavar;
    }

    private java.util.function.Predicate<BlockPos> liberado;

    /** Cells to stay out of on this trip; call right after go. */
    void evitar(PathSearch.Evita e) {
        evita = e;
    }

    /** The place it goes to stays where it is: worth a 2nd look for a ladder. Call right after go; never when chasing something that moves, the trip would start over before the look ends. */
    void destinoFixo() {
        fixo = true;
    }

    private boolean fixo;

    private PathSearch.Evita evita;
    /** After running from lava: every trip stays out of where it was coming from, for a while (set by FugaLava). */
    PathSearch.Evita perigo;
    /** Where it died twice (Persistencia); gives null when there is no such place now. A price, not a wall: the owner's order, or the only wood around, may be there. */
    java.util.function.Supplier<PathSearch.Evita> mortes;

    private PathSearch cuidado(PathSearch s) {
        s.evita = evitaTudo();
        if (mortes != null) s.mortes(mortes.get());
        s.falhas = falhas.isEmpty() ? null : this::extra;
        return s;
    }

    /** Close to who shoots at it, while it cannot take them (Viver). */
    PathSearch.Evita tiros;

    private PathSearch.Evita evitaTudo() {
        return junta(junta(evita, perigo), tiros);
    }

    private static PathSearch.Evita junta(PathSearch.Evita a, PathSearch.Evita b) {
        return a == null ? b : b == null ? a : (x, y, z) -> a.em(x, y, z) || b.em(x, y, z);
    }

    private PathSearch busca(World w, ServerPlayer p, BlockPos de) {
        custo = custoProtegido(p);
        return cuidado(new PathSearch(w, p, de, goal, dig, pegarOnde != null ? Math.min(NOS_ITEM, Config.botMaxPathNodes) : Config.botMaxPathNodes, semProtegido, custo[0]));
    }

    private static boolean lavaNoCorpo(World w, PathSearch.Step s) {
        BlockState a = w.state(s.x(), s.y(), s.z()), c = w.state(s.x(), s.y() + 1, s.z());
        return a != null && World.isLava(a) || c != null && World.isLava(c);
    }

    /** Lava right beside this cell: the body must not cut the corner. */
    private static boolean beira(World w, PathSearch.Step s) {
        for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            BlockState a = w.state(s.x() + d.getStepX(), s.y(), s.z() + d.getStepZ());
            if (a != null && World.isLava(a)) return true;
        }
        return false;
    }

    // Failures

    private record Passo(int x, int y, int z, int nx, int ny, int nz, byte move) {}

    /** lugar: the blocks there when it failed. */
    private record Falha(int vezes, long ate, int lugar) {}

    /** Steps that failed not long ago. Kept from one trip to the next: the same way would fail again. */
    private final java.util.Map<Passo, Falha> falhas = new java.util.HashMap<>();
    /** Where this trip failed since it last got closer to the goal, how often, and how close it was then. */
    private final List<BlockPos> falhouEm = new ArrayList<>();
    private int falhasTotal;
    private double falhaH = Double.MAX_VALUE;
    private String ultimaFalha = "";
    private static final int FALHAS_NO_LUGAR = 5, FALHAS_NA_VIAGEM = 40;

    private double extra(int x, int y, int z, int nx, int ny, int nz, byte move) {
        Passo s = new Passo(x, y, z, nx, ny, nz, move);
        Falha f = falhas.get(s);
        // Other blocks there now: it says nothing about the way as it is (dug around a wall that was long gone).
        return f == null || f.ate < agora || f.lugar != lugar(s) ? 0 : CustoRota.FALHA * f.vezes;
    }

    /** The blocks around the body, from the floor up, in both cells of a step. Which block, not its state: a door that opens or water that rises is the same place. */
    private int lugar(Passo s) {
        int h = 1;
        for (int c = 0; c < 2; c++) for (int dy = -1; dy <= 2; dy++) {
            BlockState b = c == 0 ? mundo.state(s.x, s.y + dy, s.z) : mundo.state(s.nx, s.ny + dy, s.nz);
            h = 31 * h + (b == null ? 0 : b.getBlock().hashCode());
        }
        return h;
    }

    /** Game time of this tick, and of the last one walked; the world as this tick sees it. */
    private long agora, andouEm;
    private World mundo;

    private void lembrarFalha(int de, int ate) {
        falhas.values().removeIf(f -> f.ate < agora);
        for (int i = Math.max(0, de); i <= Math.min(ate, path.size() - 1); i++) {
            PathSearch.Step a = antes(i), b = path.get(i);
            Passo s = new Passo(a.x(), a.y(), a.z(), b.x(), b.y(), b.z(), b.move());
            falhas.merge(s, new Falha(1, agora + CustoRota.FALHA_DURA, lugar(s)), (v, n) -> v.lugar == n.lugar ? new Falha(v.vezes + 1, n.ate, n.lugar) : n);
        }
    }

    /** The cell the step at i leaves from. */
    private PathSearch.Step antes(int i) {
        return i == 0 ? new PathSearch.Step(startPos.getX(), startPos.getY(), startPos.getZ(), PathSearch.WALK) : path.get(i - 1);
    }

    private void esquecerFalhas() {
        falhouEm.clear();
        falhasTotal = 0;
        falhaH = Double.MAX_VALUE;
        ultimaFalha = "";
    }

    /** Counts a failure here. True when the trip is over: too many in the same place, or altogether, without getting closer. */
    private boolean desiste(ServerPlayer p, String why, boolean noLugar) {
        BlockPos aqui = p.blockPosition();
        double h = goal.h(aqui.getX(), aqui.getY(), aqui.getZ());
        if (h < falhaH - 2) {
            esquecerFalhas();
            falhaH = h;
        }
        ultimaFalha = why + " at " + aqui.getX() + " " + aqui.getY() + " " + aqui.getZ();
        falhasTotal++;
        int aqui2 = 0;
        if (noLugar) {
            falhouEm.add(aqui);
            for (BlockPos q : falhouEm) if (q.distSqr(aqui) <= 4) aqui2++;
        }
        com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("ROTA_REFEITA motivo=\"{}\" em={} passo={}/{} vezes_aqui={} total={} tarefa={}",
                why, Actions.fmt(aqui), idx, path.size(), aqui2, falhasTotal, Body.tarefaAtual);
        if (aqui2 <= FALHAS_NO_LUGAR && falhasTotal <= FALHAS_NA_VIAGEM) return false;
        error = ultimaFalha;
        return true;
    }

    // Getting stuck

    private final Travada travada = new Travada();
    /** The other way, searched while it tries to come loose, and where that search started. */
    private PathSearch outra;
    private PathSearch.Result outraRota;
    private BlockPos outraDe;
    /** The memory as it was before the step that seems stuck was added; null when nothing is in doubt. */
    private java.util.Map<Passo, Falha> semPena;
    private long trocouEm = Long.MIN_VALUE / 2;
    private BlockPos trocouOnde = BlockPos.ZERO;
    /** Ticks left of steering back to the middle of the way. */
    private int voltar;

    /** It got on after all: the step is as good as before. */
    private void desfazerPena() {
        if (semPena == null) return;
        falhas.clear();
        falhas.putAll(semPena);
        semPena = null;
    }

    private void largarOutra() {
        outra = null;
        outraRota = null;
        voltar = 0;
    }

    private void logTravada(ServerPlayer p, String camada, String acao) {
        com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("TRAVADA camada={} acao={} em={} passo={}/{} tarefa={}", camada, acao, Actions.fmt(p.blockPosition()), idx, path.size(), Body.tarefaAtual);
    }

    /** Blocks a tick this step should give, by the times of CustoRota. */
    private double esperado(ServerPlayer p, World w, PathSearch.Step prev, PathSearch.Step n) {
        BlockPos b = p.blockPosition();
        double dx = n.x() + 0.5 - p.getX(), dz = n.z() + 0.5 - p.getZ();
        if (p.isInWater()) {
            if (dx * dx + dz * dz < 0.2) return 1 / (n.y() > p.getY() ? CustoRota.NADAR_SUBIR : CustoRota.NADAR_DESCER);
            return 1 / CustoRota.nadar(w.corrente(b.getX(), b.getY(), b.getZ(), dx, dz));
        }
        if (n.move() == PathSearch.CLIMB || p.onClimbable()) return 1 / CustoRota.ESCADA_SUBIR;
        if (p.isShiftKeyDown()) return 1 / CustoRota.AGACHADO;
        return 1 / (CustoRota.ANDAR * w.lento(b.getX(), b.getY(), b.getZ()));
    }

    /** Blocks left along the route, from the body. */
    private double restante(double ate) {
        double d = ate;
        for (int i = idx + 1; i < path.size() && i < idx + 64; i++) {
            PathSearch.Step a = path.get(i - 1), b = path.get(i);
            d += Math.sqrt((b.x() - a.x()) * (b.x() - a.x()) + (b.y() - a.y()) * (b.y() - a.y()) + (b.z() - a.z()) * (b.z() - a.z()));
        }
        return d + Math.max(0, path.size() - idx - 64);
    }

    /** Where it came from: the start of the line it walks, or the middle of the last cell. */
    private double[] atras(PathSearch.Step prev) {
        return reta != null ? new double[]{reta[0], reta[1]} : new double[]{prev.x() + 0.5, prev.z() + 0.5};
    }

    /** Tries to come loose: back to the middle of the way when something holds it or there is an edge or lava near, else a jump. */
    private void soltar(ServerPlayer p, World w, PathSearch.Step prev, PathSearch.Step n, boolean beira) {
        // Climbing out of water or up a ladder: only pressing on, with jump held, gets it there. Backing off starts over.
        if ((p.isInWater() || p.onClimbable()) && n.y() > p.getY()) return;
        // Held by a ladder or scaffolding: a step back or a jump would be a fall. The other way is still searched.
        BlockPos pes = p.blockPosition();
        if (w.pendurado(prev.x(), prev.y(), prev.z()) || w.pendurado(pes.getX(), pes.getY(), pes.getZ())) return;
        if (beira || !calmo(w, p.blockPosition()) || p.horizontalCollision || p.isInWater()) {
            double[] v = atras(prev);
            BlockPos b = BlockPos.containing(v[0], prev.y(), v[1]);
            PathSearch.Evita e = evitaTudo();
            // Never back into what it is getting away from
            if (e != null && e.em(b.getX(), b.getY(), b.getZ()) || lavaNoCorpo(w, prev) || beira(w, prev)) return;
            BlockState s = w.state(b);
            if (s == null || World.isLava(s)) return;
            voltar = 2;
            travada.recuo(voltar);
        } else if (p.onGround() && prev.y() - n.y() < 2) p.setJumping(true); // a jump at an edge makes the fall one block deeper
    }

    /** Both layers of getting stuck. Null to go on walking. */
    private St presa(ServerPlayer p, World w, PathSearch.Step prev, PathSearch.Step n, boolean isento, boolean beira) {
        double dx = n.x() + 0.5 - p.getX(), dy = n.y() - p.getY(), dz = n.z() + 0.5 - p.getZ();
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        // To the edge and then down: the straight line to the bottom hardly gets shorter while it walks to the edge. A slow
        // start looked stuck, and the jump to come loose made it a real fall.
        if (n.move() == PathSearch.DOWN) dist = Math.sqrt(dx * dx + dz * dz);
        Travada.Acao acao = travada.imediata(dist, esperado(p, w, prev, n), isento);
        switch (acao) {
            case SOLTAR -> {
                logTravada(p, "imediata", "solta");
                soltar(p, w, prev, n, beira);
                if (semPena == null) semPena = new java.util.HashMap<>(falhas);
                lembrarFalha(trechoDe, idx);
                outraDe = feet(w, p);
                outraRota = null;
                outra = busca(w, p, outraDe);
            }
            case SOLTOU -> {
                desfazerPena();
                largarOutra();
            }
            case TROCAR -> {
                St r = trocar(p);
                if (r != null) return r;
            }
            default -> { }
        }
        if (outra != null) {
            PathSearch.Result r = outra.step(BUDGET, prazo);
            if (r != null) {
                outra = null;
                if (r.ok() && !r.steps().isEmpty() && (partial || !r.partial())) outraRota = r;
            }
        }
        // Only the search is late, not the walk: starting it all over would not be any faster.
        if (acao == Travada.Acao.TROCAR && outra != null) return null;
        switch (travada.reserva(restante(dist), esperado(p, w, prev, n))) {
            case SOLTAR -> {
                logTravada(p, "reserva", "solta");
                soltar(p, w, prev, n, beira);
            }
            case FORCAR -> {
                logTravada(p, "reserva", "replaneja");
                return replan(p, "stuck");
            }
            default -> { }
        }
        return null;
    }

    /** Takes the other way, when there is one, it still starts here and it did not just change ways in this place. */
    private St trocar(ServerPlayer p) {
        if (outraRota == null) return null;
        BlockPos aqui = p.blockPosition();
        if (agora - trocouEm < 20 && trocouOnde.distSqr(aqui) <= 4) return null;
        if (outraDe.distSqr(aqui) > 2) {
            outraRota = null;
            return null;
        }
        logTravada(p, "imediata", "troca");
        trocouEm = agora;
        trocouOnde = aqui;
        semPena = null;
        PathSearch.Result r = outraRota;
        BlockPos de = outraDe;
        if (desiste(p, "stuck", true)) return falhou(p);
        startPos = de;
        return usar(p, new World(p.level()), r) ? St.WORKING : state;
    }

    // The way ahead

    /** What each cell of the path was when it was planned: LIVRE for the body, APOIO under it, AGUA in it, ESCADA to hold on to. */
    private byte[] era = {};
    private static final int LIVRE = 1, APOIO = 2, AGUA = 4, ESCADA = 8;

    private static byte olhar(World w, PathSearch.Step s) {
        int r = 0;
        if (w.feetOk(s.x(), s.y(), s.z()) && w.passable(s.x(), s.y() + 1, s.z())) r |= LIVRE;
        if (w.floor(s.x(), s.y() - 1, s.z())) r |= APOIO;
        if (w.water(s.x(), s.y(), s.z()) || w.water(s.x(), s.y() + 1, s.z())) r |= AGUA;
        if (w.climbable(s.x(), s.y(), s.z())) r |= ESCADA;
        return (byte) r;
    }

    /** It dug a block that held water back: until then, water in the way is its own doing. */
    private long molhouAte = Long.MIN_VALUE;

    private static boolean seguraAgua(World w, BlockPos b) {
        for (Direction d : Direction.values()) if (d != Direction.DOWN && w.water(b.getX() + d.getStepX(), b.getY() + d.getStepY(), b.getZ() + d.getStepZ())) return true;
        return false;
    }

    private static final String AGUA_NOVA = "water came into the way";

    /** Why the step at i can no longer be walked as planned, or null. */
    private String mudou(World w, int i) {
        PathSearch.Step s = path.get(i);
        BlockState pe = w.state(s.x(), s.y(), s.z()), cabeca = w.state(s.x(), s.y() + 1, s.z());
        if (pe == null || cabeca == null) return null;
        if (lavaNoCorpo(w, s)) return "lava in the way";
        if (World.dangerous(pe) || World.dangerous(cabeca)) return "something that hurts in the way";
        int e = era[i], a = olhar(w, s);
        if ((e & LIVRE) != 0 && (a & LIVRE) == 0) return "a new block in the way";
        if ((e & APOIO) != 0 && (a & APOIO) == 0) return "the ground ahead is gone";
        if ((e & APOIO) == 0 && (e & (AGUA | ESCADA)) != 0 && (a & (APOIO | AGUA | ESCADA)) == 0) return "the water or ladder ahead is gone";
        // A cell it still has to dig, or water its own digging let in, was to be expected.
        if ((e & AGUA) == 0 && (e & LIVRE) != 0 && (a & AGUA) != 0 && agora > molhouAte) return AGUA_NOVA;
        return null;
    }

    /** First step of the stretch being walked in one line (idx is its end), and the line. */
    private int trechoDe;
    private double[] reta;

    /** Cells the body touches along the line, 0.6 wide. */
    private static List<BlockPos> corredor(double x, double z, double tx, double tz, int y) {
        java.util.Set<BlockPos> out = new java.util.LinkedHashSet<>();
        double len = Math.sqrt((tx - x) * (tx - x) + (tz - z) * (tz - z));
        int partes = Math.max(1, (int) Math.ceil(len / 0.2));
        for (int i = 0; i <= partes; i++) {
            double px = x + (tx - x) * i / partes, pz = z + (tz - z) * i / partes;
            for (int c = 0; c < 4; c++) out.add(BlockPos.containing(px + ((c & 1) == 0 ? -0.3 : 0.3), y, pz + ((c & 2) == 0 ? -0.3 : 0.3)));
        }
        return new ArrayList<>(out);
    }

    /** Dry floor, room for the body, no door and no ladder. */
    private static boolean piso(World w, BlockPos b) {
        int x = b.getX(), y = b.getY(), z = b.getZ();
        return w.floor(x, y - 1, z) && w.feetOk(x, y, z) && w.passable(x, y + 1, z) && !w.water(x, y, z) && !porta(w, x, y, z)
                && !w.climbable(x, y, z) && !w.climbable(x, y + 1, z);
    }

    private static boolean porta(World w, int x, int y, int z) {
        BlockState a = w.state(x, y, z), b = w.state(x, y + 1, z);
        return a != null && World.openable(a) || b != null && World.openable(b);
    }

    /** Nothing around this cell that makes cutting a corner dangerous: lava, fire, a door, a drop of more than 3. */
    private static boolean calmo(World w, BlockPos b) {
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
            int x = b.getX() + dx, y = b.getY(), z = b.getZ() + dz;
            for (int dy = -1; dy <= 1; dy++) {
                BlockState s = w.state(x, y + dy, z);
                if (s == null || World.dangerous(s)) return false;
            }
            if (porta(w, x, y, z)) return false;
            boolean fundo = false;
            for (int dy = 0; dy >= -4 && !fundo; dy--) fundo = !w.passable(x, y + dy, z) || w.water(x, y + dy, z);
            if (!fundo) return false;
        }
        return true;
    }

    private static boolean especial(byte m) {
        return m == PathSearch.BRIDGE || m == PathSearch.PILLAR || m == PathSearch.JUMP;
    }

    /** Aims at the farthest cell, up to 4 ahead on the same level, that it can walk to in one safe line. */
    private void alisar(ServerPlayer p, World w) {
        trechoDe = idx;
        reta = null;
        if (idx >= path.size() || !p.onGround() || p.isInWater()) return;
        int y = path.get(idx).y();
        if (Math.abs(p.getY() - y) > 0.3 || idx > 0 && especial(path.get(idx - 1).move())) return;
        int fim = idx - 1;
        while (fim + 1 < path.size() && fim + 1 < idx + 4) {
            PathSearch.Step s = path.get(fim + 1);
            if (s.move() != PathSearch.WALK || s.y() != y || era[fim + 1] != (LIVRE | APOIO)) break;
            fim++;
        }
        for (int j = fim; j > idx; j--) {
            if (j + 1 < path.size() && especial(path.get(j + 1).move())) continue;
            double tx = path.get(j).x() + 0.5, tz = path.get(j).z() + 0.5;
            if (Math.hypot(tx - p.getX(), tz - p.getZ()) > 4.8) continue;
            PathSearch.Evita e = evitaTudo();
            boolean ok = true;
            for (BlockPos b : corredor(p.getX(), p.getZ(), tx, tz, y)) {
                if (piso(w, b) && calmo(w, b) && (e == null || !e.em(b.getX(), b.getY(), b.getZ()))) continue;
                ok = false;
                break;
            }
            if (!ok) continue;
            reta = new double[]{p.getX(), p.getZ(), tx, tz};
            idx = j;
            return;
        }
    }

    /** Why the rest of the line, from beside the body on, is no longer open, or null. */
    private String retaMudou(ServerPlayer p, World w) {
        double dx = reta[2] - reta[0], dz = reta[3] - reta[1], q = dx * dx + dz * dz;
        double t = q < 1e-6 ? 1 : Math.max(0, Math.min(1, ((p.getX() - reta[0]) * dx + (p.getZ() - reta[1]) * dz) / q));
        for (BlockPos b : corredor(reta[0] + dx * t, reta[1] + dz * t, reta[2], reta[3], path.get(idx).y()))
            if (w.state(b) != null && !piso(w, b)) return w.water(b.getX(), b.getY(), b.getZ()) ? AGUA_NOVA : "the way ahead changed"; // not loaded is unknown
        return null;
    }

    /** Back to walking cell by cell, from the nearest one of the line. */
    private void desfazerReta(ServerPlayer p) {
        int perto = idx;
        for (int i = trechoDe; i < idx; i++) {
            PathSearch.Step a = path.get(i), b = path.get(perto);
            if (Math.hypot(a.x() + 0.5 - p.getX(), a.z() + 0.5 - p.getZ()) < Math.hypot(b.x() + 0.5 - p.getX(), b.z() + 0.5 - p.getZ())) perto = i;
        }
        idx = trechoDe = perto;
        reta = null;
        travada.passo();
    }

    private void proximo(ServerPlayer p, World w) {
        desfazerPena();
        noPasso = 0;
        travada.passo();
        largarOutra();
        alisar(p, w);
    }

    void go(PathSearch.Goal g, boolean allowDig) {
        semProtegido = false;
        pegarOnde = null;
        fixo = false;
        liberado = null;
        evita = null;
        goal = g;
        dig = allowDig && Config.botDigForPaths;
        esquecerFalhas();
        desfazerPena();
        travada.novaRota();
        largarOutra();
        partialHops = 0;
        hopsNoGain = 0;
        bestH = Double.MAX_VALUE;
        error = "";
        alvo = null;
        state = St.WORKING;
        search = null;
        path = List.of();
        rumo.esquece();
    }

    void stop(ServerPlayer p) {
        if (digger != null && p != null) digger.cancel(p);
        digger = null;
        search = null;
        path = List.of();
        desfazerPena();
        largarOutra();
        travada.trabalhou();
        state = St.IDLE;
        if (p != null) {
            p.zza = 0;
            p.xxa = 0;
            p.setSprinting(false);
            p.setShiftKeyDown(false);
        }
    }

    /** This very trip is still on, walking or just ended. False when a reflex (eating, fighting) stopped it or took the body elsewhere. */
    boolean indoPara(PathSearch.Goal g) {
        return goal == g && state != St.IDLE;
    }

    /** Remaining path length, for progress text. */
    int remaining() {
        return Math.max(0, path.size() - idx);
    }

    static BlockPos feet(World w, ServerPlayer p) {
        BlockPos b = BlockPos.containing(p.getX(), p.getY() + 0.05, p.getZ());
        if (!w.feetOk(b.getX(), b.getY(), b.getZ())) b = b.above();
        return b;
    }

    St tick(ServerPlayer p) {
        if (state != St.WORKING) return state;
        World w = new World(p.level());
        w.liberado = liberado;
        mundo = w;
        prazo = System.nanoTime() + TEMPO_BUSCA;
        agora = p.level().getGameTime();
        // A reflex had the body for a while: it may be anywhere now, and that was not this walk being stuck.
        if (agora - andouEm > 20) travada.trabalhou();
        else if (agora - andouEm > 1) travada.novaRota();
        andouEm = agora;
        St fim = andar(p, w);
        if (fim == St.ARRIVED) travada.trabalhou();
        return fim;
    }

    private St andar(ServerPlayer p, World w) {
        if (path.isEmpty() && !procurar(p, w)) return state;
        St r = follow(p, w);
        // The way changed: look for another one in this same tick.
        if (r == St.WORKING && path.isEmpty()) procurar(p, w);
        return state;
    }

    /** Falling freely (Bot.brain, every tick). */
    boolean caindo;

    /** It is walking a way it found, not looking for one. */
    boolean noCaminho() {
        return state == St.WORKING && !path.isEmpty();
    }

    /** Starts or goes on with the search. True when there is a path to walk. */
    private boolean procurar(ServerPlayer p, World w) {
        if (caindo) {
            // From up here there is no way to anything, and it will be somewhere else in a moment.
            search = null;
            guardada = null;
            return false;
        }
        if (search == null) {
            BlockPos f = feet(w, p);
            if (goal.reached(f.getX(), f.getY(), f.getZ())) {
                alvo = goal.alvo(f.getX(), f.getY(), f.getZ());
                state = St.ARRIVED;
                return false;
            }
            startPos = f;
            guardada = null;
            search = busca(w, p, f);
            buscaTicks = 0;
            buscaMax = 0;
        }
        long t0 = System.nanoTime();
        PathSearch.Result r = search.step(BUDGET, prazo);
        buscaTicks++;
        buscaMax = Math.max(buscaMax, System.nanoTime() - t0);
        if (r == null) return false;
        search = null;
        if (guardada != null) {
            // That was the 2nd look, down the ladder.
            if (!r.ok() || r.partial() || r.tempo() + r.risco() >= guardada.tempo() + guardada.risco()) r = guardada;
            guardada = null;
        } else if (fixo && dig && r.ok() && !r.partial() && !r.steps().isEmpty() && startPos.getY() - r.steps().get(r.steps().size() - 1).y() >= 3) {
            Integer fundo = w.fundoDaEscada(startPos, ESCADA_PERTO);
            if (fundo != null) {
                guardada = r;
                search = busca(w, p, startPos).pelaEscada(fundo, r);
                return false;
            }
        }
        alvo = r.alvo();
        // Getting closer to an item it cannot reach is of no use.
        if (pegarOnde != null && r.partial()) r = new PathSearch.Result(List.of(), false, "no way to the item", 0, 0, 0, 0, r.nos(), r.alvo(), new int[0], new double[0]);
        if (!r.ok()) {
            error = ultimaFalha.isEmpty() ? r.error() : r.error() + " (before that: " + ultimaFalha + ")";
            state = St.FAILED;
            // Only when there is no way at all: being stuck or a door on the way says nothing about the item.
            if (pegarOnde != null && falhasTotal == 0) prende(p, w);
            return false;
        }
        // Following someone looks for a way many times a second: only long ones, or now and then.
        if (r.steps().size() >= 24 || buscaTicks > 1 || agora - logRota >= 100) {
            logRota = agora;
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("ROTA passos={} custo={} tempo={}t risco={}t nos={} busca_ticks={} busca_ms_max={} parcial={} tarefa={}", r.steps().size(),
                    n0(r.custo()), n0(r.tempo()), n0(r.risco()), r.nos(), buscaTicks, String.format(java.util.Locale.ROOT, "%.1f", buscaMax / 1e6), r.partial(), Body.tarefaAtual);
        }
        return usar(p, w, r);
    }

    /** A way that puts down a task's material, and the 2nd search that measures the detour for the log, in the world as it was then. */
    private record Medida(PathSearch busca, World mundo, PathSearch.Result rota, double[] custo, long tarefa) {}

    private final java.util.ArrayDeque<Medida> medidas = new java.util.ArrayDeque<>();
    /** Cells of a measure in a tick: nobody waits for it. */
    private static final int BUDGET_MEDIDA = 400;

    private void medir(ServerPlayer p, PathSearch.Result r) {
        World era = new World(p.level());
        era.liberado = liberado;
        era.comoEra = new java.util.HashMap<>();
        PathSearch s = cuidado(new PathSearch(era, p, startPos, goal, dig, Config.botMaxPathNodes, true, CustoBloco.NAO_RECUPERAVEL));
        medidas.add(new Medida(s, era, r, custo, Body.tarefaAtual));
        if (medidas.size() > 4) decisaoTravessia(p, medidas.poll(), null);
    }

    /** Every tick of the bot, walking or not. */
    void medirDesvios(ServerPlayer p) {
        Medida m = medidas.peek();
        if (m == null) return;
        PathSearch.Result a = m.mundo.level == p.level() ? m.busca.step(BUDGET_MEDIDA, Long.MAX_VALUE) : null;
        if (a == null && m.mundo.level == p.level()) return;
        medidas.poll();
        decisaoTravessia(p, m, a);
    }

    /** The bot is about to change this cell: the measures go on seeing what was there. */
    private void vaiMudar(BlockPos b) {
        for (Medida m : medidas) {
            BlockState s = m.mundo.state(b);
            if (s != null) m.mundo.comoEra.putIfAbsent(b.asLong(), s);
        }
    }

    /** The way down it already has, while it looks for a better one by a ladder at most this far from the start. */
    private PathSearch.Result guardada;
    private static final int ESCADA_PERTO = 8;

    private int buscaTicks;
    private long buscaMax, logRota = Long.MIN_VALUE / 2;

    private static String n0(double v) {
        return String.format(java.util.Locale.ROOT, "%.0f", v);
    }

    /** Starts walking this result, that begins at startPos. False when there is nothing to walk. */
    private boolean usar(ServerPlayer p, World w, PathSearch.Result r) {
        if (r.protegidos() > 0) medir(p, r);
        alvo = r.alvo();
        path = new ArrayList<>(r.steps());
        partial = r.partial();
        naMao = r.naMao();
        ticksNaMao = r.ticksNaMao();
        idx = 0;
        era = new byte[path.size()];
        for (int i = 0; i < era.length; i++) era[i] = olhar(w, path.get(i));
        travada.novaRota();
        if (registro != null) registro.rota(w, r);
        if (path.isEmpty()) {
            state = partial ? St.FAILED : St.ARRIVED;
            if (partial) error = "no way to get any closer";
            return false;
        }
        proximo(p, w);
        return true;
    }

    /** [cost per protected block, kind: 0 left behind, 1 taken back by the mining sweep, 2 put back at the destination]. */
    private double[] custo = {CustoBloco.NAO_RECUPERAVEL, 0};

    /**
     * Cost of putting down a block a task needs: the task collects that very item at the
     * destination (put back by mining one more), or the mining sweep takes back what it pillared or bridged with
     * (taken back): only the time to place and break; otherwise it is left behind (100 steps of detour).
     */
    private static net.minecraft.world.item.ItemStack firstStack(ServerPlayer p, String id) {
        for (int i = 0; i < 36; i++) {
            var s = p.getInventory().getItem(i);
            if (!s.isEmpty() && Inv.id(s.getItem()).equals(id)) return s;
        }
        return net.minecraft.world.item.ItemStack.EMPTY;
    }

    private static double[] custoProtegido(ServerPlayer p) {
        Bot b = BotManager.botDe(p.getUUID());
        if (b == null) return new double[]{CustoBloco.NAO_RECUPERAVEL, 0};
        String usa = null;
        var prot = Inv.protegido(p);
        for (int slot : Inv.ordemEntulho(p)) {
            var s = p.getInventory().getItem(slot);
            if (prot.test(s)) {
                usa = Inv.id(s.getItem());
                break;
            }
        }
        Task t = b.tasks.currentTask();
        if (usa != null && t != null && t.argumentos().has("drop") && usa.equals(t.argumentos().get("drop").getAsString()))
            return new double[]{CustoBloco.protegido(true, 20), 2};
        // Taken back by the mining sweep only counts when the material is this task's own: a block another open task
        // needs (the cobblestone of a pending furnace) is not this task's to recover: 100.
        if (b.action instanceof Actions.Mine && usa != null) {
            String id = usa;
            boolean deOutra = Inv.protegido(p, t == null ? 0 : t.id()).test(firstStack(p, id));
            if (!deOutra) return new double[]{CustoBloco.protegido(true, 20), 1};
        }
        return new double[]{CustoBloco.NAO_RECUPERAVEL, 0};
    }

    /**
     * The chosen path puts down a task's material; a is the real detour, by a 2nd search that may not (2i), or null when
     * it was not measured. Writes the decision with its numbers to the log and the diary.
     */
    private static void decisaoTravessia(ServerPlayer p, Medida m, PathSearch.Result a) {
        PathSearch.Result r = m.rota;
        double[] custo = m.custo;
        String desvio = a == null ? "nao_medido" : a.ok() && !a.partial() ? String.format(java.util.Locale.ROOT, "%.0f", a.custo()) : "inalcancavel";
        String repor = custo[1] == 2 ? "reposto" : custo[1] == 1 ? "recuperavel" : "nao_recuperavel";
        String caminho = String.format(java.util.Locale.ROOT, "%.0f", r.custo());
        String porBloco = String.format(java.util.Locale.ROOT, "%.1f", custo[0]);
        com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("DECISAO_TRAVESSIA desvio={} caminho_com_bloco={} colocar={} repor={} custo_por_bloco={} escolha=bloco tempo={}t risco={}t tarefa={}",
                desvio, caminho, r.protegidos(), repor, porBloco, n0(r.tempo()), n0(r.risco()), m.tarefa);
        Atividade.ev("DECISAO_TRAVESSIA", "bot", p.getGameProfile().name(), "desvio", desvio, "caminho_com_bloco", caminho, "colocar", r.protegidos(),
                "repor", repor, "custo_por_bloco", porBloco, "escolha", "bloco", "tarefa", m.tarefa);
    }

    private St replan(ServerPlayer p, String why) {
        return replan(p, why, trechoDe, idx);
    }

    /** The steps from de to ate cannot be walked: remembers it and drops the path; the search starts again right away. */
    private St replan(ServerPlayer p, String why, int de, int ate) {
        semPena = null;
        lembrarFalha(de, ate);
        return refazer(p, why);
    }

    /** Same, when the world changed: the new search sees that by itself, no step gets dearer. */
    private St refazer(ServerPlayer p, String why) {
        // Water that is still spreading changes the way cell by cell: not the same failure again and again.
        boolean fim = desiste(p, why, !why.equals(AGUA_NOVA));
        if (digger != null) digger.cancel(p);
        digger = null;
        path = List.of();
        largarOutra();
        travada.novaRota();
        p.zza = 0;
        return fim ? falhou(p) : St.WORKING;
    }

    private St falhou(ServerPlayer p) {
        p.zza = 0;
        largarOutra();
        return state = St.FAILED;
    }

    private St follow(ServerPlayer p, World w) {
        if (idx >= path.size()) {
            if (partial) {
                // Far trips are walked leg by leg. Keep going while the legs get closer, however far it is.
                BlockPos f = feet(w, p);
                double h = goal.h(f.getX(), f.getY(), f.getZ());
                if (h < bestH - 3) {
                    bestH = h;
                    hopsNoGain = 0;
                } else if (++hopsNoGain >= 4) {
                    error = "the way there is blocked at " + f.getX() + " " + f.getY() + " " + f.getZ();
                    return state = St.FAILED;
                }
                if (++partialHops > 2000) {
                    error = "the way there is too long, stopped at " + f.getX() + " " + f.getY() + " " + f.getZ();
                    return state = St.FAILED;
                }
                esquecerFalhas();
                path = List.of();
                return St.WORKING;
            }
            p.zza = 0;
            p.setSprinting(false);
            p.setShiftKeyDown(false);
            return state = St.ARRIVED;
        }
        PathSearch.Step n = path.get(idx);
        PathSearch.Step prev = antes(idx);

        // The world changed since the path was made: never walk up to it, look for another way at once.
        for (int i = idx; i < Math.min(path.size(), idx + 3); i++) {
            String why = mudou(w, i);
            if (why != null) {
                if (registro != null) registro.mudou(path.get(i).pos(), why);
                return refazer(p, why);
            }
        }
        if (reta != null) {
            String why = retaMudou(p, w);
            if (AGUA_NOVA.equals(why) && agora <= molhouAte) {
                desfazerReta(p);
                return follow(p, w);
            }
            if (why != null) return refazer(p, why);
        }

        // Clear the way first
        if (digger != null) {
            StringBuilder why = new StringBuilder();
            int r = digger.tick(p, why);
            travada.trabalhou();
            if (r == 0) return St.WORKING;
            if (r > 0 && seguraAgua(w, digger.pos)) molhouAte = agora + 100;
            digger = null;
            if (r < 0) return replan(p, why.toString());
            noPasso = 0;
        }
        for (BlockPos b : toClear(prev, n)) {
            if (!w.passable(b.getX(), b.getY(), b.getZ()) && !(b.getY() == n.y() && w.feetOk(b.getX(), b.getY(), b.getZ()))) {
                BlockState s = w.state(b);
                if (s != null && World.openable(s)) continue;
                // Not what was planned any more: a block somebody built, or lava behind it that another block had hidden.
                if (!dig || !w.diggable(b.getX(), b.getY(), b.getZ(), false)) return replan(p, "path blocked");
                vaiMudar(b);
                digger = new Body.Digger(b);
                return St.WORKING;
            }
        }

        // Doors and gates in the way, in the next cell or in the doorway it stands in
        for (PathSearch.Step c : new PathSearch.Step[]{n, prev}) {
            for (int dy = 0; dy <= 1; dy++) {
                BlockPos b = new BlockPos(c.x(), c.y() + dy, c.z());
                BlockState s = w.state(b);
                if (s != null && World.openable(s) && !World.isOpen(s)) {
                    if (Body.eyeDist(p, b) < 4.5) {
                        if (doorWait-- <= 0) {
                            Body.useOn(p, b, Body.faceToward(p, b), false);
                            BlockState after = w.state(b);
                            if (after != null && World.isOpen(after)) openedDoor = s.getBlock() instanceof net.minecraft.world.level.block.DoorBlock
                                    && s.hasProperty(net.minecraft.world.level.block.DoorBlock.HALF)
                                    && s.getValue(net.minecraft.world.level.block.DoorBlock.HALF) == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER ? b.below() : b;
                            if (after != null && World.openable(after) && !World.isOpen(after)) return replan(p, "a door that does not open");
                            doorWait = 10;
                        }
                        p.zza = 0;
                        return St.WORKING;
                    }
                }
            }
        }
        closeDoorBehind(p, w, n);

        // Bridging and pillaring: the block goes in first
        if (n.move() == PathSearch.BRIDGE || n.move() == PathSearch.PILLAR) {
            St r = placeFor(p, w, prev, n);
            if (r != null) return r;
        } else {
            // Down through scaffolding only sneaking; anywhere else that would hold it on the ladder. And only with the
            // whole body inside the cell: sneaking, the game does not let it off the edge of the floor beside.
            boolean desce = n.move() == PathSearch.CLIMB && n.y() < prev.y() && w.andaime(n.x(), n.y(), n.z())
                    && Math.abs(n.x() + 0.5 - p.getX()) < 0.19 && Math.abs(n.z() + 0.5 - p.getZ()) < 0.19;
            if (p.isShiftKeyDown() != desce) p.setShiftKeyDown(desce);
        }

        double tx = n.x() + 0.5, tz = n.z() + 0.5;
        double dx = tx - p.getX(), dz = tz - p.getZ();
        double horiz = Math.sqrt(dx * dx + dz * dz);
        double dy = p.getY() - n.y();
        boolean last = idx == path.size() - 1;
        boolean supported = p.onGround() || p.isInWater() || p.onClimbable();
        boolean beira = beira(w, n) || beira(w, prev);
        // An open door still takes a strip of its cell: go in by the middle, or the shoulder catches on it.
        boolean estreito = beira || !last && porta(w, path.get(idx + 1).x(), path.get(idx + 1).y(), path.get(idx + 1).z());
        double tol = estreito ? noPasso > 20 ? 0.3 : 0.2 : last ? 0.3 : 0.45;
        if (horiz < tol && dy > -0.65 && dy < 0.8 && (supported || Math.abs(dy) < 0.25)) {
            idx++;
            proximo(p, w);
            return follow(p, w);
        }
        double[] de = atras(prev), depois = estreito ? null : depois(w, prev, n);
        // Past the middle with the next one open ahead: done, wherever it comes down.
        if (supported && depois != null && dy > -0.65 && dy < 0.8 && Rumo.passou(p.getX(), p.getZ(), de[0], de[1], tx, tz)) {
            idx++;
            proximo(p, w);
            return follow(p, w);
        }
        // A fall can carry it past this step and onto the next one: that one is done too, never back for the first.
        for (int j = idx + 1; reta == null && supported && !estreito && j < path.size() && j <= idx + 2 && desce(path.get(j - 1)) && desce(path.get(j)); j++) {
            PathSearch.Step s = path.get(j);
            double sy = p.getY() - s.y();
            if (Math.hypot(s.x() + 0.5 - p.getX(), s.z() + 0.5 - p.getZ()) >= (j == path.size() - 1 ? 0.3 : 0.45) || sy <= -0.65 || sy >= 0.8) continue;
            idx = j + 1;
            proximo(p, w);
            return follow(p, w);
        }
        // Off the path means far from this step, or outside the heights between the last step and this one
        // (a drop into deep water is a legal step that starts well above it).
        if (horiz > 5 || p.getY() < Math.min(prev.y(), n.y()) - 3 || p.getY() > Math.max(prev.y(), n.y()) + 3) {
            return replan(p, "pushed off the path");
        }

        noPasso++;
        boolean cai = !supported && p.getY() > n.y() + 0.2 && p.getDeltaMovement().y < -0.1;
        // Too high up a ladder to get off it: the head is against the rock over the way out. Pushing would climb on.
        boolean desliza = p.onClimbable() && !p.onGround() && n.y() <= prev.y() && p.getY() > n.y() + 0.1 && (n.x() != p.blockPosition().getX() || n.z() != p.blockPosition().getZ())
                && !(w.passable(n.x(), (int) Math.floor(p.getY()), n.z()) && w.passable(n.x(), (int) Math.floor(p.getY() + p.getBbHeight() - 0.01), n.z()));
        boolean isento = cai || desliza || p.hurtTime > 0 || noPasso <= 12 && (n.y() > prev.y() || n.move() == PathSearch.JUMP);
        St preso = presa(p, w, prev, n, isento, beira);
        if (preso != null) return preso;

        if (voltar > 0 && !cai) {
            // Back to the middle of the way it came by, off whatever holds it.
            voltar--;
            double vx = atras(prev)[0], vz = atras(prev)[1];
            double d = Math.hypot(vx - p.getX(), vz - p.getZ());
            p.setSprinting(false);
            if (d >= 0.15) Body.anda(p, (vx - p.getX()) / d, (vz - p.getZ()) / d);
            return St.WORKING;
        }

        // It looks along the way and turns like a player; the keys take it where it has to be.
        if (n.move() == PathSearch.JUMP) Body.face(p, tx, tz); // the sprint jump pushes where it looks
        else Body.setRot(p, rumo.olha(p.getYRot(), p.getX(), p.getZ(), frente()), 10f);
        double[] v = Rumo.empurra(p.getX(), p.getZ(), de[0], de[1], tx, tz, depois, tol);
        if (!desliza) Body.anda(p, v[0], v[1]);
        boolean water = p.isInWater();
        boolean up = n.y() > prev.y();
        if (water) {
            // floor(y) was wrong here: a bot hovering just under a whole block counted as one level lower and swam up forever.
            if (n.y() > p.getY() - 0.2 || p.isEyeInFluid(FluidTags.WATER) && n.y() >= prev.y() && n.y() > p.getY() - 0.6) p.setJumping(true);
            else if (n.y() < p.getY() - 0.3) {
                // Dive like a player holding sneak (the client does this, a server side body has to do it itself).
                p.setDeltaMovement(p.getDeltaMovement().add(0, -0.04, 0));
            }
        } else if (p.onClimbable() && n.y() > p.getY() - 0.1 && (!p.onGround() || n.y() > p.getY() + 0.1)) { // from its foot it just walks off
            p.setJumping(true);
        } else if (up && p.onGround() && horiz < 1.6 && p.getY() < n.y() - 0.05) { // up there already: walk, a hop on the spot gains no speed
            p.setJumping(true);
        } else if (p.horizontalCollision && p.onGround() && !beira && prev.y() - n.y() < 2
                && !(p.onClimbable() && n.y() <= prev.y()) // on a ladder a jump is a climb
                && !(n.y() < prev.y() && w.pendurado(prev.x(), prev.y(), prev.z()))) {
            p.setJumping(true);
        }
        p.setSprinting(Config.botSprint && !water && p.getFoodData().getFoodLevel() > 6 && (reta != null || straightAhead()) && horiz > 0.9 && !beira
                && Math.abs(Rumo.dif(p.getYRot(), Rumo.angulo(dx, dz))) < 50);

        if (n.move() == PathSearch.JUMP && !water) {
            // Run at the edge and jump just before it, like a player.
            int sx = Integer.signum(n.x() - prev.x()), sz = Integer.signum(n.z() - prev.z());
            double along = (p.getX() - (prev.x() + 0.5)) * sx + (p.getZ() - (prev.z() + 0.5)) * sz;
            p.setSprinting(Config.botSprint && p.getFoodData().getFoodLevel() > 6);
            if (p.onGround() && along >= 0.25 && along < 1.1) p.setJumping(true);
            if (p.onGround() && p.getY() < n.y() - 0.5) return replan(p, "missed a jump");
        }

        return St.WORKING;
    }

    /** Puts the block a bridge or pillar step needs. Null when it is there and the bot can move on. */
    private St placeFor(ServerPlayer p, World w, PathSearch.Step prev, PathSearch.Step n) {
        BlockPos cell = new BlockPos(n.x(), n.y() - 1, n.z());
        if (w.floor(cell.getX(), cell.getY(), cell.getZ())) {
            placeFails = 0;
            return null;
        }
        if (Inv.count(p, Inv.colocavel(p)) == 0 && ++noPasso <= 20 && !p.level().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
                p.getBoundingBox().inflate(1.5), e -> Inv.JUNK.test(e.getItem())).isEmpty()) {
            // The route counts on what it dug on the way: half a second until the drop can be picked up.
            p.zza = 0;
            p.xxa = 0;
            return St.WORKING;
        }
        if (Inv.count(p, Inv.colocavel(p)) == 0) return replan(p, "out of blocks to bridge or pillar with");
        if (!w.air(cell.getX(), cell.getY(), cell.getZ()) && !w.passable(cell.getX(), cell.getY(), cell.getZ())) return null;
        p.setSprinting(false);
        p.zza = 0;
        // Placing is work, but only while blocks do go down.
        if (++noPasso > 60) return replan(p, "could not place a block");
        boolean pillar = n.move() == PathSearch.PILLAR;
        if (pillar) {
            // Jump, and at the top of the jump put the block where the feet were.
            if (p.onGround() && p.getY() < cell.getY() + 0.5) p.setJumping(true);
            if (p.getY() < cell.getY() + 1.0) return St.WORKING;
        } else {
            // Sneak at the edge so the momentum does not carry it off, then place against the floor it stands on.
            p.setShiftKeyDown(true);
            if (!p.onGround()) return St.WORKING;
        }
        if (placeWait-- > 0) return St.WORKING;
        Body.lookAt(p, net.minecraft.world.phys.Vec3.atCenterOf(cell));
        // Free junk by preference; the item a task collects or reserved only when nothing else is left.
        Inv.prepararColoca(pillar ? "torre" : "ponte", Inv.holdEntulho(p));
        vaiMudar(cell);
        String err = Body.place(p, cell);
        if (err != null) {
            placeWait = 4;
            if (++placeFails > 5) {
                placeFails = 0;
                return replan(p, "could not " + (pillar ? "pillar up" : "bridge") + " (" + err + ")");
            }
            return St.WORKING;
        }
        placeWait = 2;
        noPasso = 0;
        travada.trabalhou();
        {
            pillared.add(cell);
            if (pillared.size() > 64) pillared.remove(0);
        }
        return St.WORKING;
    }

    private void closeDoorBehind(ServerPlayer p, World w, PathSearch.Step next) {
        BlockPos d = openedDoor;
        if (d == null) return;
        BlockState s = w.state(d);
        if (s == null || !World.openable(s) || !World.isOpen(s)) {
            openedDoor = null;
            return;
        }
        double far = Body.eyeDist(p, d);
        if (far > 6) {
            openedDoor = null;
            return;
        }
        // Past it: not in the doorway, not about to walk back through it, and nobody else in it.
        if (far < 1.8 || next.x() == d.getX() && next.z() == d.getZ()) return;
        for (int i = idx; i < Math.min(path.size(), idx + 3); i++) {
            PathSearch.Step st = path.get(i);
            if (st.x() == d.getX() && st.z() == d.getZ()) return;
        }
        net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(d).expandTowards(0, 1, 0);
        if (!p.level().getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class, box).isEmpty()) return;
        if (far > 4.5) return;
        Body.useOn(p, d, Body.faceToward(p, d), false);
        openedDoor = null;
    }

    private final Rumo rumo = new Rumo();

    /** The middles of the next cells of the way, for where to look. */
    private double[][] frente() {
        double[][] f = new double[Math.min(4, path.size() - idx)][];
        for (int i = 0; i < f.length; i++) f[i] = new double[]{path.get(idx + i).x() + 0.5, path.get(idx + i).z() + 0.5};
        return f;
    }

    private static boolean desce(PathSearch.Step s) {
        return s.move() == PathSearch.DOWN || s.move() == PathSearch.WALK;
    }

    /** The middle of the cell after n, when it is straight on, level or one down, open and safe to be carried to; else null. */
    private double[] depois(World w, PathSearch.Step prev, PathSearch.Step n) {
        if (reta != null || idx + 1 >= path.size() || !desce(n)) return null;
        PathSearch.Step s = path.get(idx + 1);
        if (!desce(s) || s.y() > n.y() || s.y() < n.y() - 1 || s.x() - n.x() != n.x() - prev.x() || s.z() - n.z() != n.z() - prev.z()) return null;
        if (idx + 2 < path.size() && especial(path.get(idx + 2).move())) return null;
        for (BlockPos b : toClear(n, s)) if (!w.passable(b.getX(), b.getY(), b.getZ())) return null;
        BlockPos b = s.pos();
        PathSearch.Evita e = evitaTudo();
        return w.floor(s.x(), s.y() - 1, s.z()) && calmo(w, b) && !beira(w, s) && (e == null || !e.em(s.x(), s.y(), s.z())) ? new double[]{s.x() + 0.5, s.z() + 0.5} : null;
    }

    private boolean straightAhead() {
        if (idx + 3 > path.size()) return false;
        PathSearch.Step a = path.get(idx), b = path.get(idx + 1), c = path.get(idx + 2);
        int dx1 = b.x() - a.x(), dz1 = b.z() - a.z(), dx2 = c.x() - b.x(), dz2 = c.z() - b.z();
        return dx1 == dx2 && dz1 == dz2 && a.y() == b.y() && b.y() == c.y() && a.move() == PathSearch.WALK && b.move() == PathSearch.WALK;
    }

    /** Blocks that must be empty before stepping from prev to n, top first. */
    private static List<BlockPos> toClear(PathSearch.Step prev, PathSearch.Step n) {
        List<BlockPos> out = new ArrayList<>(4);
        switch (n.move()) {
            case PathSearch.UP -> {
                out.add(new BlockPos(prev.x(), prev.y() + 2, prev.z()));
                out.add(new BlockPos(n.x(), n.y() + 1, n.z()));
                out.add(new BlockPos(n.x(), n.y(), n.z()));
            }
            case PathSearch.DOWN -> {
                out.add(new BlockPos(n.x(), prev.y() + 1, n.z()));
                out.add(new BlockPos(n.x(), prev.y(), n.z()));
                if (n.y() == prev.y() - 1) out.add(new BlockPos(n.x(), n.y(), n.z()));
            }
            case PathSearch.DIG_DOWN -> out.add(new BlockPos(n.x(), n.y(), n.z()));
            case PathSearch.PILLAR -> out.add(new BlockPos(n.x(), n.y() + 1, n.z()));
            case PathSearch.JUMP -> {
                out.add(new BlockPos(n.x(), n.y() + 1, n.z()));
                out.add(new BlockPos(n.x(), n.y(), n.z()));
            }
            case PathSearch.WALK, PathSearch.BRIDGE -> {
                out.add(new BlockPos(n.x(), n.y() + 1, n.z()));
                out.add(new BlockPos(n.x(), n.y(), n.z()));
            }
            default -> { }
        }
        return out;
    }

    static boolean isCardinal(Direction d) {
        return d.getAxis().isHorizontal();
    }
}
