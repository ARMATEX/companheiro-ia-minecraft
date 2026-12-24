package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.Config;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Not dying for nothing, and getting over a death. A reflex: it takes the body when a fight
 * would be lost against something that shoots, or with no weapon at all; hides (walls, a hole with a lid, a corner), heals
 * and leaves another way. After a death it comes first: safe, healed, armed; only then the queue goes on (Bot.reflexo).
 * Every stage has a limit, so it always ends. What the old reflexes do well (creepers, a horde with blocks in the bag, the
 * Nether, things that fly) stays theirs. Server thread.
 */
final class Viver implements Persistencia.Cuida {
    private enum Fase { NADA, ESCONDER, CURAR, SAIR }

    private final Bot b;

    Viver(Bot b) {
        this.b = b;
    }

    private record Visto(Mob m, boolean ve) {}

    private static final int RODADAS = 6, ESCONDER_MAX = 400, CURAR_MAX = 1800, SAIR_MAX = 1200, SERIE_MAX = 3600, FOLGA_DEPOIS = 600;
    /** Health to go on with; in a hole, with them outside, it stays until it is nearly full. */
    private static final float CURADO = 16, CHEIO = 19;

    private Fase fase = Fase.NADA;
    private int desde;
    /** Times it hid since it was last at peace, and when that began: past the limits it gets on with it for a while. */
    private int rodadas, serieDesde, deNovoEm, pazEm, esperaAte;
    private List<Visto> vistos = List.of();
    private boolean chance = true;
    /** Monsters that saw it, or were after it, since it was last at peace. */
    private final Set<UUID> jaViu = new HashSet<>();
    private Toca toca;
    private Tunel tunel;
    /** The bottom of the hole it is hiding in, or the end of its tunnel; null in the open. */
    private BlockPos buraco;
    /** Those who shoot and could see it from around, seen or not: its trips and the wood it picks keep away from them. */
    private List<Vec3> atiradores = List.of();
    private PathSearch.Goal fuga;
    private int fugaAte, semFugaAte, semTunelAte, esperaDesde = -1;
    /** Since when it has been hiding on and off without a moment of peace, -1 when it has not; and whether the owner was told. */
    private int semPazDesde = -1;
    private boolean avisouEspera;
    /** All of that together: past it the queue gets its turn even with bare hands, and from then on more often. */
    private static final int SEM_PAZ_MAX = 24000;

    /** Past that limit it still waits this long for them to step away from its door. */
    static final int TETO_FOLGA = 2400;

    private boolean passouDoTeto() {
        return semPazDesde >= 0 && b.tickCount - semPazDesde > SEM_PAZ_MAX;
    }
    private int semTocaAte, procurouEm = -100;
    private PathSearch.Goal indo;
    private int desligadoAte;

    /** Just came back to life: nothing starts before it is safe and healed. */
    private boolean recuperando;
    private int recuperaDesde;
    private static final int RECUPERA_MAX = 2400;

    // ---- What stands there

    /** Monsters close by that matter: those after it, and, while it hides or has just come back, any that could be. */
    private void olhar(ServerPlayer p) {
        boolean todos = recuperando || fase != Fase.NADA;
        List<Visto> l = new ArrayList<>();
        for (Mob m : p.level().getEntitiesOfClass(Mob.class, p.getBoundingBox().inflate(20), m -> m.isAlive() && m instanceof Enemy && !antigo(m) && Actions.attackable(b, m, p))) {
            boolean ele = m.getTarget() == p;
            double d = m.distanceTo(p);
            if (!ele && (!todos || m instanceof NeutralMob || d > 16)) continue;
            boolean ve = m.hasLineOfSight(p);
            if (ele || ve) jaViu.add(m.getUUID());
            // Behind rock, in a cave below, it does not know it is there. Hidden, those it knows are still waiting outside.
            if (ele || ve || d <= 4 || d <= 10 && fase != Fase.NADA && jaViu.contains(m.getUUID())) l.add(new Visto(m, ve));
        }
        l.sort(java.util.Comparator.comparingDouble(v -> v.m.distanceTo(p)));
        vistos = l;
        chance = Combate.temChance(eu(p), l.stream().map(v -> inimigo(v.m, p)).toList());
        // Its trips keep away from who shoots, unless it can take them.
        List<Vec3> tiros = chance ? new ArrayList<>() : new ArrayList<>(l.stream().filter(v -> Fight.shooter(v.m)).map(v -> v.m.position()).toList());
        if (todos || armar || b.tickCount - escondeuEm < 1200) {
            List<Mob> longe = p.level().getEntitiesOfClass(Mob.class, p.getBoundingBox().inflate(32, 8, 32), m -> m.isAlive() && m instanceof Enemy && !(m instanceof NeutralMob)
                    && !antigo(m) && Fight.shooter(m) && Actions.attackable(b, m, p) && l.stream().noneMatch(v -> v.m == m));
            for (Mob m : longe) if (!Combate.temChance(eu(p), List.of(inimigo(m, p)))) tiros.add(m.position());
        }
        atiradores = tiros;
        b.nav.tiros = tiros.isEmpty() ? null : (x, y, z) -> {
            for (Vec3 t : tiros) {
                double dx = t.x - x - 0.5, dy = t.y - y, dz = t.z - z - 0.5;
                if (dx * dx + dy * dy + dz * dz < 100) return true;
            }
            return false;
        };
    }

    /** The older reflexes know better what to do about these. */
    private static boolean antigo(Mob m) {
        return m instanceof Creeper || m instanceof net.minecraft.world.entity.monster.warden.Warden || m instanceof net.minecraft.world.entity.monster.Blaze
                || m instanceof net.minecraft.world.entity.monster.Ghast || m instanceof net.minecraft.world.entity.monster.Phantom;
    }

    private static Combate.Eu eu(ServerPlayer p) {
        int i = Fight.bestWeapon(p);
        double dps = Fight.dps(i < 0 ? ItemStack.EMPTY : p.getInventory().getItem(i));
        return new Combate.Eu(p.getHealth() + p.getAbsorptionAmount(), dps, p.getArmorValue(), Fight.hasShield(p));
    }

    private static Combate.Inimigo inimigo(LivingEntity m, ServerPlayer p) {
        boolean atira = Fight.shooter(m);
        double golpe = atira ? 4 : m.getAttribute(Attributes.ATTACK_DAMAGE) == null ? 3 : m.getAttributeValue(Attributes.ATTACK_DAMAGE);
        double dificuldade = switch (p.level().getDifficulty()) {
            case PEACEFUL -> 0;
            case EASY -> 0.75;
            case NORMAL -> 1;
            case HARD -> 1.5;
        };
        return new Combate.Inimigo(m.getHealth(), golpe * dificuldade, atira, m.distanceTo(p));
    }

    private boolean alguemAtira() {
        return vistos.stream().anyMatch(v -> Fight.shooter(v.m));
    }

    /** The kit does not go for this one: next to who shoots, when something farther will do. What is at hand is fine. */
    boolean perigoso(Action a, BlockPos c) {
        ServerPlayer p = b.player();
        if (a == kitAcao && fase != Fase.NADA && p != null && abreCaverna(new World(p.level()), c, p)) return true;
        if (a != kitAcao || atiradores.isEmpty() || p == null || c.distSqr(p.blockPosition()) <= 25) return false;
        Vec3 v = Vec3.atCenterOf(c);
        return atiradores.stream().anyMatch(t -> t.distanceTo(v) < 14);
    }

    /** Beside this block there is a hollow that is not its own hole: digging it lets them in. */
    private static boolean abreCaverna(World w, BlockPos c, ServerPlayer p) {
        for (Direction d : Direction.values()) {
            BlockPos v = c.relative(d);
            if ((w.passable(v.getX(), v.getY(), v.getZ()) || w.water(v.getX(), v.getY(), v.getZ())) && v.distSqr(p.blockPosition()) > 5) return true;
        }
        return false;
    }

    private boolean noBuraco(ServerPlayer p) {
        BlockPos c = p.blockPosition();
        return buraco != null && Math.abs(c.getX() - buraco.getX()) + Math.abs(c.getZ() - buraco.getZ()) <= 1 && Math.abs(c.getY() - buraco.getY()) <= 1;
    }

    /** What it still has out there runs out: no waiting for the day. */
    private boolean pressa() {
        return fins.values().stream().anyMatch(f -> !f.largado && f.idade < ItensDaMorte.DURA);
    }

    /** Somebody can hurt it where it is now. */
    private boolean exposto(ServerPlayer p) {
        return exposto(p, Esconderijo.LONGE);
    }

    /** alcance: farther than this who shoots does not reach it, unless something just did. */
    private boolean exposto(ServerPlayer p, double alcance) {
        return vistos.stream().anyMatch(v -> v.m.isAlive() && v.ve && Esconderijo.alcanca(Fight.shooter(v.m), v.m.distanceTo(p), alcance, p.hurtTime > 0));
    }

    // ---- Is it safe out there? The one judge, for the shelter, the hole and the pillar

    /**
     * Nobody out there can reach it or shoot at it, or it can take them. meus: blocks of its own that hide it now; who would
     * see it without them counts. A creeper always counts. Being hit is never safe.
     */
    private boolean seguro(ServerPlayer p, java.util.Collection<BlockPos> meus) {
        vence = false;
        boolean creeper = false;
        List<Combate.Inimigo> l = new ArrayList<>();
        for (Mob m : hostis(p)) {
            double d = m.distanceTo(p);
            boolean sabe = m.getTarget() == p || d <= 8 && jaViu.contains(m.getUUID()) || d <= 3 && Math.abs(m.getY() - p.getY()) < 2 || veria(m, p, meus);
            if (!sabe) continue;
            if (m instanceof Creeper) {
                creeper |= d <= 8;
            } else l.add(inimigo(m, p));
        }
        if (creeper || !l.isEmpty()) pazEm = b.tickCount; // they are still there, also while it is closed in and olhar does not run
        // It could take them: then it still does not take its own wall down in the face of one.
        vence = !creeper && !l.isEmpty() && Fight.weaponName(p) != null && Combate.temChance(eu(p), l) && !aPorta(p, meus);
        return p.hurtTime == 0 && !creeper && (l.isEmpty() || vence);
    }

    /** Of the last look (seguro): they are out there, and it is armed and can take them. By day it goes at them instead of waiting for them to leave. */
    private boolean vence;

    /** Somebody who could hurt it the moment it opens: only that keeps it in when the owner calls. */
    boolean aPorta(ServerPlayer p, java.util.Collection<BlockPos> meus) {
        if (p.hurtTime > 0) return true;
        for (Mob m : hostis(p)) {
            double d = m.distanceTo(p);
            if (m instanceof Creeper ? d <= 6 : Fight.shooter(m) ? d < Esconderijo.LONGE && veria(m, p, meus) : d <= 4) return true;
        }
        return false;
    }

    /** May it open what hides it (or climb down)? */
    boolean podeAbrir(ServerPlayer p, java.util.Collection<BlockPos> meus) {
        return seguro(p, meus) || chamado() && !aPorta(p, meus);
    }

    /** Out of the shelter or the hole: safe right there, and not into a night it does not live through (Abrigo.sairAgora). The owner's call only asks for the first. */
    boolean podeSair(ServerPlayer p, java.util.Collection<BlockPos> meus) {
        return podeAbrir(p, meus) && (chamado() || vence && !noite(p) || Abrigo.sairAgora(noite(p), Fight.weaponName(p) != null, p.getArmorValue(), b.tickCount - pazEm, mortesAqui(p) > 0));
    }

    /** Dark where monsters come up by themselves: the surface at night. Down in a cave the hour changes nothing. */
    private static boolean noite(ServerPlayer p) {
        ServerLevel l = p.level();
        if (l.dimension() != net.minecraft.world.level.Level.OVERWORLD || l.getDifficulty() == net.minecraft.world.Difficulty.PEACEFUL) return false;
        BlockPos c = p.blockPosition();
        return l.getOverworldClockTime() % 24000 >= 12500 && l.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, c.getX(), c.getZ()) - c.getY() <= 8;
    }

    /** Its deaths of the last ten minutes within 64 blocks. */
    private long mortesAqui(ServerPlayer p) {
        long agora = b.server.overworld().getGameTime();
        String dim = p.level().dimension().identifier().toString();
        return fins.entrySet().stream().filter(e -> agora - e.getKey() < 12000 && e.getValue().dim.equals(dim) && e.getValue().lugar.distSqr(p.blockPosition()) < 64 * 64).count();
    }

    private List<Mob> hostis(ServerPlayer p) {
        return p.level().getEntitiesOfClass(Mob.class, p.getBoundingBox().inflate(16), m -> m.isAlive() && m instanceof Enemy && (!(m instanceof NeutralMob) || m.getTarget() == p) && Actions.attackable(b, m, p));
    }

    /** It sees the bot, or would if these blocks were not there. */
    private static boolean veria(Mob m, ServerPlayer p, java.util.Collection<BlockPos> meus) {
        for (double h : new double[]{p.getEyeHeight(), 0.6}) {
            var r = p.level().clip(new ClipContext(m.getEyePosition(), p.position().add(0, h, 0), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, m));
            if (r.getType() == HitResult.Type.MISS || meus.contains(r.getBlockPos())) return true;
        }
        return false;
    }

    /** Blocks from this cell to the nearest of them, 16 when there is none. */
    double maisPerto(ServerPlayer p, BlockPos c) {
        return hostis(p).stream().mapToDouble(m -> m.position().distanceTo(Vec3.atBottomCenterOf(c))).min().orElse(16);
    }

    /** The four sides, the one they are nearest to first. */
    List<Direction> ladosDoPerigo(ServerPlayer p) {
        List<Direction> l = new ArrayList<>(Direction.Plane.HORIZONTAL.stream().toList());
        List<Mob> eles = hostis(p);
        BlockPos c = p.blockPosition();
        l.sort(java.util.Comparator.comparingDouble(d -> eles.stream().mapToDouble(m -> m.position().distanceTo(Vec3.atBottomCenterOf(c.relative(d)))).min().orElse(16)));
        return l;
    }

    /** Walls did not close here: not on this spot again, a hole or another place. */
    void naoFecha(BlockPos at) {
        naoFecham.add(at.asLong());
    }

    private final Set<Long> naoFecham = new HashSet<>();

    /** The lid over it. */
    private static List<BlockPos> tampa(ServerPlayer p) {
        return List.of(p.blockPosition().above(2));
    }

    /** From the shelter, out by a tunnel under their feet, when digging here is quick. */
    boolean comecaTunel(ServerPlayer p) {
        largaTunel(p);
        if (hostis(p).isEmpty()) return false; // it only waits for the day
        tunel = Tunel.comeca(p, hostis(p).stream().map(m -> m.position()).toList(), false);
        if (tunel != null) ClaudeCompanion.LOG.info("TUNEL de={} para={} do_abrigo=true", Actions.fmt(p.blockPosition()), tunel.d.getName());
        return tunel != null;
    }

    /** 1 out, 0 working, -1 it does not work out. */
    int cavarTunel(ServerPlayer p) {
        int r = tunel == null ? -1 : tunel.tick(p);
        if (r == 0) return 0;
        largaTunel(p);
        buraco = p.blockPosition(); // also when it stopped half way: what is around it is still its cover
        return r;
    }

    private Toca descida;
    /** Times it went deeper since it was last at peace. */
    private int descidas;
    /** Came down from a shelter that was watched: the way out is a tunnel, not the lid. */
    private boolean saiPorTunel;

    /** Inside its closed walls: a hole in the floor of them. False when it does not fit here. */
    boolean comecaDescer(ServerPlayer p) {
        if (p.level().dimension() == net.minecraft.world.level.Level.NETHER || descidas >= 2 || (descida = Toca.comeca(p, 600)) == null) return false;
        if (!descida.tres()) { // two deep there is no roof for a tunnel
            descida = null;
            return false;
        }
        descidas++;
        ClaudeCompanion.LOG.info("ABRIGO_DESCE em={} vida={}", Actions.fmt(p.blockPosition()), Math.round(p.getHealth()));
        return true;
    }

    /** Under cover in its hole: nobody else gets the body this tick. */
    boolean escondidoNoBuraco(ServerPlayer p) {
        return fase != Fase.NADA && noBuraco(p);
    }

    /** 1 down there with the lid on, 0 digging, -1 it does not work out. */
    int descer(ServerPlayer p) {
        int r = descida == null ? -1 : descida.tick(p);
        buraco = p.blockPosition(); // on the way down too, and when it stops half way: still under cover
        serieDesde = b.tickCount;
        if (r == 0) return 0;
        if (descida != null) descida.larga(p);
        descida = null;
        if (r > 0) {
            muda(Fase.CURAR);
            saiPorTunel = true;
            semTunelAte = 0;
        }
        return r;
    }

    void avisaPreso(ServerPlayer p) {
        if (avisouEspera) return;
        avisouEspera = true;
        b.say(b.rec.ownerName + ", estou fechado num abrigo em " + Actions.fmt(p.blockPosition()) + ": não é seguro sair agora (inimigos em volta, ou noite e eu sem arma). Saio assim que der.");
    }

    /** The owner called and nobody can hurt it on the spot: it goes, instead of hiding or fighting with bare hands. */
    boolean atendendo(ServerPlayer p) {
        return !vistos.isEmpty() && !chance && Fight.weaponName(p) == null && chamado() && !exposto(p);
    }

    /** "Vem cá" or "me segue"; "espera" is no reason to come out. */
    boolean chamado() {
        return b.tasks.hasControl() && (b.tasks.controlName().equals("COME") || b.tasks.controlName().equals("FOLLOW"));
    }

    /** Last tick it was hiding. */
    private int escondeuEm = -100000;

    /** With nothing to do it does not walk back to a place under the eyes of who it has just run from. */
    boolean vigiado(Vec3 lugar) {
        return atiradores.stream().anyMatch(t -> t.distanceTo(lugar) < Esconderijo.LONGE);
    }

    // ---- Asked by others

    private String ouviu = "";
    private int ouviuEm = -100000;
    private long avisouTarefa = -1;

    /** The owner's last line to the AI: a fight he asks for himself is his decision. */
    void ouviu(String fala) {
        ouviu = fala;
        ouviuEm = b.tickCount;
    }

    /** Why it does not start (or go on with) this fight; null to fight. The AI asking changes nothing; the owner does, after a warning. */
    String recusa(ServerPlayer p, LivingEntity alvo, long tarefa) {
        if (!Config.botDefend || !(alvo instanceof Enemy)) return null;
        List<Combate.Inimigo> l = new ArrayList<>();
        l.add(inimigo(alvo, p));
        for (Visto v : vistos) if (v.m != alvo && v.m.isAlive()) l.add(inimigo(v.m, p));
        var eu = eu(p);
        if (Combate.temChance(eu, l)) return null;
        String arma = Fight.weaponName(p), porque = String.format(Locale.ROOT, "%s with health %.0f/20 and %s, against %d", alvo.getName().getString(), p.getHealth(),
                arma == null ? "no weapon" : arma, l.size());
        if (b.tasks.ordemDoDono(tarefa) && b.tickCount - ouviuEm < 6000 && Combate.pedeLuta(ouviu)) {
            if (avisouTarefa != tarefa) b.licoes.contestaLuta(tarefa, ouviu, eu, l, Fight.dps(new ItemStack(Items.STONE_SWORD)));
            avisouTarefa = tarefa;
            return null;
        }
        ClaudeCompanion.LOG.info("LUTA_RECUSADA tarefa={} {} dano_esperado={}", tarefa, porque, Math.round(Combate.danoEsperado(eu, l)));
        return "too dangerous: " + porque + ". Get a sword (stone is cheap), food and health first";
    }

    /** Safe, healed and armed: the queue may go on. Always true again after a while. */
    @Override
    public boolean pronto(ServerPlayer p) {
        return ocupado().isEmpty();
    }

    /** What it is at, empty when nothing (Bot.reflexo): meanwhile the queue starts nothing. */
    String ocupado() {
        return fase != Fase.NADA ? "esconder" : recuperando ? "recuperar" : armar && temTrabalho() ? "kit" : "";
    }

    /** Something to go on with, and nobody told it to stand still or to come. */
    private boolean temTrabalho() {
        return !b.tasks.paradoAgora() && !b.tasks.hasControl() && !b.tasks.idle();
    }

    // ---- Death

    private static final class Fim {
        BlockPos lugar;
        String dim;
        List<Combate.Inimigo> inimigos;
        boolean iaLa, fundo;
        /** Ticks the place has been loaded since: only then do the drops grow old. */
        int idade;
        /** It decided to leave the things there. */
        boolean largado;
    }

    /** One for each death, by the time of it (Insistencia.Morte.quando): each has its own things, place and enemies. */
    private final Map<Long, Fim> fins = new java.util.TreeMap<>();
    private boolean flecha;

    /** Called at the moment of death, before it comes back. a: what it was doing. */
    void morreu(ServerPlayer p, DamageSource src, Action a) {
        recuperando = true; // so that it looks at everything around
        olhar(p);
        Fim fim = new Fim();
        long agora = b.server.overworld().getGameTime(); // the same tick as Persistencia.morreu
        fins.keySet().removeIf(q -> agora - q > ItensDaMorte.DURA * 4L);
        fins.put(agora, fim);
        fim.lugar = p.blockPosition();
        fim.dim = p.level().dimension().identifier().toString();
        fim.inimigos = vistos.stream().map(v -> inimigo(v.m, p)).toList();
        fim.iaLa = a != null && a.kind.equals("mine");
        fim.fundo = p.level().getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, fim.lugar.getX(), fim.lugar.getZ()) - fim.lugar.getY() > 8;
        if (agora - foiBuscar < 3000) morreuBuscando = agora;
        flecha = src != null && src.is(net.minecraft.tags.DamageTypeTags.IS_PROJECTILE);
        ClaudeCompanion.LOG.info("MORTE_ANALISE em={} dim={} causa={} quem={} inimigos={} atiram={} luz={} dia={} fazendo={}", Actions.fmt(fim.lugar), fim.dim, src == null ? "?" : src.getMsgId(),
                src == null || src.getEntity() == null ? "ninguem" : BuiltInRegistries.ENTITY_TYPE.getKey(src.getEntity().getType()).getPath(), vistos.size(),
                vistos.stream().filter(v -> Fight.shooter(v.m)).count(), p.level().getMaxLocalRawBrightness(fim.lugar), p.level().getOverworldClockTime() % 24000 < 12500,
                a == null ? "nada" : a.kind);
        larga(null);
        catarAte = 0;
        fase = Fase.NADA;
        rodadas = deNovoEm = 0;
        recuperaDesde = -1;
        armar = true;
        comecaKit();
    }

    /** How long a death keeps it from that place, and how far around. In reach already, it is not going anywhere. */
    private static final int MORTE_RECENTE = 12000, EM_VOLTA = 24, AQUI = 12;
    private int barradosEm = -1;
    private Map<BlockPos, String> barrados = Map.of();

    /** Places of recent deaths in this dimension it should not walk back to as it is now, and why (ItensDaMorte.voltar). */
    private Map<BlockPos, String> barrados(ServerPlayer p) {
        if (barradosEm == b.tickCount) return barrados;
        barradosEm = b.tickCount;
        if (!Config.botDefend || fins.isEmpty()) return barrados = Map.of();
        long agora = b.server.overworld().getGameTime();
        String dim = p.level().dimension().identifier().toString();
        List<Fim> l = fins.entrySet().stream().filter(e -> agora - e.getKey() < MORTE_RECENTE && e.getValue().dim.equals(dim)).map(Map.Entry::getValue).toList();
        boolean noite = p.level().getOverworldClockTime() % 24000 >= 12500;
        Map<BlockPos, String> r = new HashMap<>();
        for (Fim f : l) {
            List<Fim> la = l.stream().filter(o -> o.lugar.distSqr(f.lugar) <= EM_VOLTA * EM_VOLTA).toList();
            List<Combate.Inimigo> quem = la.stream().map(o -> o.inimigos).max(java.util.Comparator.comparingInt(List::size)).orElse(List.of());
            // A fall by day killed it, not somebody who is still there.
            if (quem.isEmpty() && !noite && !f.fundo) continue;
            String nao = ItensDaMorte.voltar(eu(p), Fight.weaponName(p) != null, quem, noite, la.size() > 1 || agora - morreuBuscando < MORTE_RECENTE);
            if (!nao.isEmpty()) r.put(f.lugar, nao);
        }
        return barrados = r;
    }

    boolean barraAlgo(ServerPlayer p) {
        return !barrados(p).isEmpty();
    }

    /** Why it does not go to this spot now, null when it may. */
    String barrado(ServerPlayer p, BlockPos c) {
        if (c.distSqr(p.blockPosition()) <= AQUI * AQUI) return null;
        for (var e : barrados(p).entrySet()) if (e.getKey().distSqr(c) <= EM_VOLTA * EM_VOLTA) return e.getValue();
        return null;
    }

    private void contaIdade() {
        if (b.tickCount % 20 != 0) return;
        for (Fim fim : fins.values()) {
            ServerLevel l = b.lugares.nivel(fim.dim);
            if (l != null && l.isLoaded(fim.lugar)) fim.idade += 20;
        }
    }

    /** World time it last set out for its things, and last died within two and a half minutes of that. */
    private long foiBuscar = Long.MIN_VALUE / 2, morreuBuscando = Long.MIN_VALUE / 2;

    /** Is it worth going back for what it dropped? Asked once it is armed. tentativa: 1 for the first trip for these same things. Says in one line why not. */
    @Override
    public boolean valeItens(ServerPlayer p, BlockPos lugar, String dim, long quando, Map<String, Integer> perdidos, int tentativa, boolean queimou) {
        Fim fim = fins.get(quando);
        boolean meu = fim != null;
        long idade = meu ? fim.idade : b.server.overworld().getGameTime() - quando;
        double dist = Math.sqrt(p.distanceToSqr(Vec3.atCenterOf(lugar)));
        var c = ItensDaMorte.decidir(perdidos, dist, meu && fim.iaLa, idade, dim.equals(p.level().dimension().identifier().toString()), queimou, eu(p), meu ? fim.inimigos : List.of(), tentativa,
                p.level().getOverworldClockTime() % 24000 >= 12500, meu && fim.fundo, b.server.overworld().getGameTime() - morreuBuscando < 12000);
        if (c.vale()) foiBuscar = b.server.overworld().getGameTime();
        ClaudeCompanion.LOG.info("DECISAO_ITENS_DA_MORTE vale={} refazer={}t tempo={}t risco={}t prazo={}t itens={} distancia={} tentativa={} porque={}", c.vale(), Math.round(c.refazer()),
                Math.round(c.tempo()), Math.round(c.risco()), Math.round(c.resta()), perdidos.values().stream().mapToInt(Integer::intValue).sum(), Math.round(dist), tentativa,
                c.porque().isEmpty() ? "vale" : c.porque());
        if (meu) fim.largado = !c.vale();
        if (!c.vale() && !perdidos.isEmpty()) deixados.computeIfAbsent(c.porque(), k -> new java.util.LinkedHashSet<>()).add(Actions.fmt(lugar));
        return c.vale();
    }

    /** What it leaves, why and where: the deaths are decided one after the other, and the owner reads one line about them all. */
    private final Map<String, Set<String>> deixados = new java.util.LinkedHashMap<>();

    private void contaDeixados() {
        if (deixados.isEmpty()) return;
        List<String> l = new ArrayList<>();
        deixados.forEach((porque, onde) -> l.add("em " + String.join(" e em ", onde) + " (" + porque + ")"));
        deixados.clear();
        b.say(b.rec.ownerName + ", deixo para trás o que caiu " + String.join(" e ", l) + ". Sigo com o trabalho.");
    }

    // ---- Every tick, before the old reflexes fight

    /** True while it has the body. */
    boolean tick(ServerPlayer p) {
        contaDeixados();
        if (!Config.botDefend || b.tickCount < desligadoAte) {
            if (fase != Fase.NADA || recuperando || armar) desiste(p);
            atiradores = List.of();
            devolve(p, false);
            return false;
        }
        try {
            contaIdade();
            boolean corpo = fazer(p);
            if (corpo && fase != Fase.NADA) b.esqueceLuta();
            devolve(p, corpo);
            return corpo;
        } catch (RuntimeException e) {
            // A defect here must not leave it standing for ever.
            ClaudeCompanion.LOG.warn("VIVER_DESLIGADO por 5 min", e);
            desligadoAte = b.tickCount + 6000;
            desiste(p);
            devolve(p, false);
            return false;
        }
    }

    /** The action it holds up, and where that one was standing. */
    private Action parada;
    private BlockPos paradaEm;

    /** Done with the body: an action left waiting somewhere else picks its target again from here. */
    private void devolve(ServerPlayer p, boolean corpo) {
        if (corpo) {
            if (b.action != null && b.action != parada) {
                parada = b.action;
                paradaEm = p.blockPosition();
            }
            return;
        }
        if (parada == null) return;
        // Also in between (a monster stops the kit, and the action gets its turn meanwhile).
        if (b.action == parada && !parada.done() && paradaEm.distSqr(p.blockPosition()) > 16) {
            ClaudeCompanion.LOG.info("ACAO_RETOMADA {} tarefa={} parou={} agora={}", parada.kind, parada.taskId, Actions.fmt(paradaEm), Actions.fmt(p.blockPosition()));
            parada.resumed();
        } else if (b.action == parada && !ocupado().isEmpty()) return; // not far yet, and not over
        parada = null;
    }

    /** The kit does not get on (Olheiro): on without it. Hiding and getting over a death have their own limits. */
    void largarKit(ServerPlayer p) {
        if (fase == Fase.NADA && !recuperando) desiste(p);
    }

    private void desiste(ServerPlayer p) {
        larga(p);
        fase = Fase.NADA;
        recuperando = armar = false;
    }

    private void larga(ServerPlayer p) {
        if (toca != null) toca.larga(p);
        toca = null;
        if (descida != null) descida.larga(p);
        descida = null;
        saiPorTunel = false;
        largaTunel(p);
        indo = fuga = null;
        if (kitAcao != null && p != null) kitAcao.cleanup(b, p);
        kitAcao = null;
        if (catar != null && p != null) catar.cleanup(b, p);
        catar = null;
        if (p != null) b.nav.stop(p);
        b.nav.tiros = null;
    }

    private boolean fazer(ServerPlayer p) {
        if (p.level().dimension() == net.minecraft.world.level.Level.NETHER && !(descanso && fase == Fase.CURAR)) {
            // Its own reflexes know the Nether; and there is no wood nor stone for a kit.
            if (fase != Fase.NADA || recuperando || armar) desiste(p);
            atiradores = List.of();
            return false;
        }
        if (recuperando && recuperaDesde < 0) recuperaDesde = b.tickCount;
        if (recuperando && b.tickCount - recuperaDesde > RECUPERA_MAX) recuperando = false;
        // Out of sight and healing it stays (CURAR_MAX ends that): out there with little health is where it dies.
        // In a hole the wait has its own limit too (esperar).
        boolean curando = fase == Fase.CURAR && !exposto(p) && (noBuraco(p) || p.getHealth() < alvoDaCura && Bot.canHeal(p));
        // Time spent hiding is not time spent on the kit.
        if (fase != Fase.NADA && armar && armarDesde >= 0 && b.tickCount - armarInicio < KIT_TOTAL) armarDesde++;
        if (fase != Fase.NADA && passouDoTeto() && (!noBuraco(p) || !aPorta(p, tampa(p)) || b.tickCount - semPazDesde > SEM_PAZ_MAX + TETO_FOLGA)) return chega(p, "teto");
        if (fase != Fase.NADA && !curando && b.tickCount - serieDesde > SERIE_MAX) return chega(p, "tempo");
        if (b.outroReflexo()) return false;
        Action a = b.action;
        if (a != null && !a.done() && (!a.interruptible() || a.ownsCombat())) return false;
        if (b.tickCount % 5 == 0 || recuperaDesde == b.tickCount) olhar(p);
        if (fase != Fase.NADA && !descanso) escondeuEm = b.tickCount;
        if (creeperVem(p)) return false; // the old reflex runs from him
        if (!vistos.isEmpty()) pazEm = b.tickCount;
        else if (b.tickCount - pazEm > 200) {
            rodadas = 0;
            if (fase == Fase.NADA) {
                jaViu.clear();
                covasRuins.clear();
                naoFecham.clear();
                descidas = 0;
                semPazDesde = -1;
                avisouEspera = false;
            }
        }
        return switch (fase) {
            case NADA -> nada(p);
            case ESCONDER -> esconder(p);
            case CURAR -> curar(p);
            case SAIR -> sair(p);
        };
    }

    /** Hiding got it nowhere: for half a minute it goes on as if it were not there, the old reflexes fight. */
    private boolean chega(ServerPlayer p, String porque) {
        ClaudeCompanion.LOG.info("ESCONDER_DESISTE motivo={} vezes={} em={} vida={}", porque, rodadas, Actions.fmt(p.blockPosition()), Math.round(p.getHealth()));
        larga(p);
        fase = Fase.NADA;
        rodadas = 0;
        recuperando = false;
        // With bare hands the old reflexes only get it killed: it goes on hiding, another way.
        boolean teto = passouDoTeto();
        if (teto) b.acabouAbrigo();
        deNovoEm = b.tickCount + (Fight.weaponName(p) == null && !teto ? 40 : FOLGA_DEPOIS);
        if (teto) {
            semPazDesde = b.tickCount - SEM_PAZ_MAX + SERIE_MAX;
            armar = false; // the kit would hold the queue as well
            kitDeNovo = b.tickCount + FOLGA_DEPOIS;
        }
        return false;
    }

    private int semFugirAte;

    /** Told by Bot: there was nowhere to run. For a moment it digs in or fights instead of standing there trying again. */
    void fugaFalhou() {
        semFugirAte = b.tickCount + 60;
    }

    /** One is about to blow up right here, and sees it. */
    boolean creeperAceso(ServerPlayer p) {
        return b.tickCount >= semFugirAte && p.level().getEntitiesOfClass(Creeper.class, p.getBoundingBox().inflate(5), m -> m.isAlive() && m.getSwellDir() > 0)
                .stream().anyMatch(c -> c.distanceTo(p) <= 5 && c.hasLineOfSight(p));
    }

    /** A creeper coming at it while it is at its kit, picking up or on the way to hide: drops that and runs, before he is close enough to light. */
    private boolean creeperVem(ServerPlayer p) {
        if (noBuraco(p) || b.tickCount < semFugirAte) return false;
        boolean bate = Fight.meleeCreeper(p); // the old reflex hits him back, or runs once he lights: it only needs the body
        for (Creeper c : p.level().getEntitiesOfClass(Creeper.class, p.getBoundingBox().inflate(7), m -> m.isAlive() && (m.getTarget() == p || m.getSwellDir() > 0))) {
            if (c.distanceTo(p) > (bate ? 5 : 7) || !c.hasLineOfSight(p)) continue;
            if (bate) return true;
            ClaudeCompanion.LOG.info("CREEPER_VEM em={} dist={} fazia={}", Actions.fmt(c.blockPosition()), Math.round(c.distanceTo(p)), kitAcao != null ? "kit" : fase);
            if (kitAcao != null) kitAcao.cleanup(b, p);
            kitAcao = null;
            if (toca != null) toca.larga(p);
            toca = null;
            b.fugirDe(p, c.position());
            return true;
        }
        return false;
    }

    private boolean nada(ServerPlayer p) {
        boolean desarmado = Fight.weaponName(p) == null;
        if (!chance && !vistos.isEmpty() && (alguemAtira() || desarmado) && b.tickCount >= deNovoEm && !atendendo(p)) {
            if (rodadas == 0) serieDesde = b.tickCount;
            if (semPazDesde < 0) semPazDesde = b.tickCount;
            if (++rodadas > RODADAS) return chega(p, "vezes");
            Mob m = vistos.get(0).m;
            ClaudeCompanion.LOG.info("ESCONDER de={} inimigos={} vida={} arma={} em={} vez={}", BuiltInRegistries.ENTITY_TYPE.getKey(m.getType()).getPath(), vistos.size(), Math.round(p.getHealth()),
                    Fight.weaponName(p), Actions.fmt(p.blockPosition()), rodadas);
            if (rodadas == 1) b.session.event(String.format(Locale.ROOT, "Hiding from a %s (%d monsters), health %.0f/20%s: I heal first and leave another way.", m.getName().getString(), vistos.size(),
                    p.getHealth(), desarmado ? ", no weapon" : ""), false);
            b.largarLuta(p);
            if (kitAcao != null) {
                kitAcao.cleanup(b, p);
                kitAcao = null;
            }
            muda(Fase.ESCONDER);
            return esconder(p);
        }
        if (catarBlocos(p)) return true;
        if (recuperando) {
            if (!vistos.isEmpty()) return false; // it can take them, or there is no more hiding: the old reflexes fight
            if (p.getHealth() < CURADO && Bot.canHeal(p)) {
                p.zza = 0;
                return true;
            }
            if (!b.firme()) return true;
            // It has died here again and again tonight: into the ground until the day, or until it has a weapon.
            if (!noBuraco(p) && b.tickCount >= noiteDeNovo && mortesAqui(p) >= 2 && !Abrigo.sairAgora(noite(p), !desarmado, p.getArmorValue(), b.tickCount - pazEm, true)) {
                ClaudeCompanion.LOG.info("NOITE_NO_BURACO em={} mortes_aqui={}", Actions.fmt(p.blockPosition()), mortesAqui(p));
                serieDesde = b.tickCount;
                noiteDeNovo = b.tickCount + 600; // no ground for a hole: it goes on, and asks again later
                muda(Fase.ESCONDER);
                esperaDia = true;
                return true;
            }
            recuperando = false;
            ClaudeCompanion.LOG.info("RECUPERADO vida={} em={} depois de {}t falta_kit={}", Math.round(p.getHealth()), Actions.fmt(p.blockPosition()), b.tickCount - recuperaDesde, faltaKit(p));
        }
        if (armar && temTrabalho()) {
            if (armarDesde < 0) armarDesde = b.tickCount;
            // Not under attack; but its time runs out either way, or the queue would wait for ever.
            return (vistos.isEmpty() || b.tickCount - armarDesde > KIT_MAX) && kit(p);
        }
        if (kitAcao != null) {
            kitAcao.cleanup(b, p); // "pare" or "vem cá" in the middle
            kitAcao = null;
        }
        return false;
    }

    /** Until when, and how, it picks up the blocks of the shelter it has just taken down. */
    private int catarAte;
    private Action catar;

    /** Its walls that still stand: they come down last of all, and only while it is safe; or they stay there. */
    private final List<BlockPos> sobras = new ArrayList<>();

    /** Told by Bot when it is out of the shelter, with what it left standing. */
    void saiuDoAbrigo(List<BlockPos> dePe) {
        sobras.clear();
        sobras.addAll(dePe);
        catarAte = b.tickCount + 600;
    }

    private boolean catarBlocos(ServerPlayer p) {
        if (b.tickCount >= catarAte && catar == null) return false;
        boolean pode = b.tickCount < catarAte && vistos.isEmpty() && !b.tasks.hasControl() && !b.tasks.paradoAgora() && seguro(p, List.of());
        if (pode && catar == null) {
            sobras.removeIf(c -> p.level().getBlockState(c).canBeReplaced() || Construcoes26.deOutro(p.level(), c) || c.distSqr(p.blockPosition()) > 64);
            catar = sobras.isEmpty() ? new Actions.Collect(Inv.JUNK, 4) : new Actions.BreakAt(sobras.remove(0)).noBuild();
        }
        if (catar == null) return false;
        if (pode) {
            catar.ticks++;
            Body.tarefaAtual = 0;
            catar.tick(b, p);
            if (!catar.done() && catar.ticks <= 200) return true;
            if (catar instanceof Actions.Collect) catarAte = 0;
        }
        catar.cleanup(b, p);
        b.nav.stop(p);
        catar = null;
        return pode && catarAte > 0;
    }

    private void muda(Fase f) {
        fase = f;
        desde = b.tickCount;
        indo = fuga = cova = null;
        ServerPlayer p = b.player();
        largaTunel(p);
        esperaDesde = -1;
        if (f == Fase.ESCONDER && kitAcao != null) {
            if (p != null) kitAcao.cleanup(b, p);
            kitAcao = null;
        }
        descanso = false;
        alvoDaCura = CURADO;
        esperaDia = false;
    }

    /** Hiding from the night, with nobody in sight. */
    private boolean esperaDia;
    private int noiteDeNovo;

    /** Healing because the work asked for it (Cuidado), not because it hid: also in the Nether. */
    private boolean descanso;
    private double alvoDaCura = CURADO;

    /** The work stops here until it has this much health. False when it cannot now. */
    boolean descansar(ServerPlayer p, double ate) {
        if (!Config.botDefend || b.tickCount < desligadoAte || fase != Fase.NADA) return false;
        if (rodadas == 0) serieDesde = b.tickCount;
        muda(Fase.CURAR);
        descanso = true;
        alvoDaCura = Math.max(ate, Math.min(CURADO, p.getMaxHealth()));
        return true;
    }

    /** Hungry and nothing to eat: the kit, with food in it, now. False when there is no wild animal near, or it tried a moment ago. */
    boolean buscarComida(ServerPlayer p) {
        if (!Config.botDefend || b.tickCount < desligadoAte || fase != Fase.NADA || armar || b.tickCount < Math.max(kitDeNovo, comidaDeNovo)
                || p.level().dimension() == net.minecraft.world.level.Level.NETHER || !faltaComida(p)) return false;
        comidaDeNovo = b.tickCount + 600; // none: looks again in 30 s, not every second
        if (!caca(p)) return false;
        ClaudeCompanion.LOG.info("KIT_COMIDA fome={} vida={}", p.getFoodData().getFoodLevel(), Math.round(p.getHealth()));
        armar = true;
        comecaKit();
        return true;
    }

    // ---- Out of sight

    private boolean esconder(ServerPlayer p) {
        p.zza = 0;
        if (b.tickCount - desde > ESCONDER_MAX && toca == null) {
            // Running around in the open counts as one more failure, and the next one is another way.
            b.nav.stop(p);
            if (cova != null) covasRuins.add(covaEm.asLong());
            if (++rodadas > RODADAS) return chega(p, "vezes");
            muda(Fase.ESCONDER);
        }
        // On the run it does not stop at the very edge of their reach.
        boolean exposto = exposto(p, fuga != null ? Esconderijo.LONGE + 4 : Esconderijo.LONGE);
        if (exposto) cova = null;
        int aguenta = exposto ? Esconderijo.aguenta(eu(p), vistos.stream().filter(v -> v.ve && v.m.isAlive()).map(v -> inimigo(v.m, p)).toList()) : 600;
        if (toca != null) {
            int r = exposto && toca.resta(p) > aguenta ? -1 : toca.tick(p);
            if (r == 0) return true;
            toca.larga(p);
            toca = null;
            if (r > 0) {
                buraco = p.blockPosition();
                ClaudeCompanion.LOG.info("TOCA em={} vida={} vez={}", Actions.fmt(buraco), Math.round(p.getHealth()), rodadas);
                muda(Fase.CURAR);
                return true;
            }
            semTocaAte = b.tickCount + 60;
        }
        boolean dentro = noBuraco(p);
        // Out of sight in the open lasts until they walk up: a hole, when there is healing to do or it was found once already.
        boolean cavar = exposto || !dentro && (esperaDia || p.getHealth() < CURADO && Bot.canHeal(p) || rodadas >= 2 && !vistos.isEmpty());
        if (!cavar) {
            b.nav.stop(p);
            muda(Fase.CURAR);
            return true;
        }
        Mob perto = null, atira = null;
        for (Visto v : vistos) {
            if (!v.m.isAlive()) continue;
            if (Fight.shooter(v.m)) atira = atira == null ? v.m : atira; // the nearest first
            else if (perto == null && v.m.distanceTo(p) < 6) perto = v.m;
        }
        // Somebody at its heels: outrun him first, there is no time to dig.
        if (!dentro && perto != null && b.runFrom(p, perto.position())) return true;
        // One choice between the hole and the walls (Abrigo.escolher). Blocks a task counts on only when it is about life.
        Toca aqui = b.tickCount >= semTocaAte ? Toca.comeca(p, 600) : null;
        int faltam = dentro || !p.onGround() || naoFecham.contains(p.blockPosition().asLong()) ? 0 : Vanilla.Bunker.faltam(p.level(), p.blockPosition());
        boolean paredes = faltam > 0 && Inv.count(p, p.getHealth() <= 8 ? Inv.JUNK : Inv.entulhoLivre(p)) >= faltam;
        Abrigo.Qual qual = Abrigo.escolher(aqui == null ? -1 : aqui.tempo, aqui == null ? 0 : aqui.some, paredes ? 2 * faltam + 2 : -1, faltam, aguenta);
        if (qual == Abrigo.Qual.CASULO && b.abrigar(p)) {
            ClaudeCompanion.LOG.info("ABRIGO_ESCOLHA casulo blocos={} buraco={}t aguenta={}t", faltam, aqui == null ? -1 : aqui.tempo, aguenta);
            muda(Fase.CURAR);
            return false; // the old reflex builds it
        }
        if (aqui != null && aqui.some <= aguenta) {
            toca = aqui;
            b.nav.stop(p);
            fuga = null; // or the wider reach of the run would call it off
            return true;
        }
        if (!exposto && !dentro && vaiCavar(p)) return true;
        if (!exposto) {
            b.nav.stop(p);
            muda(Fase.CURAR);
            return true;
        }
        if (atira == null || dentro) return false;
        // A corner is good for once: found there, it goes far instead.
        return fuga == null && rodadas < 2 && canto(p) || foge(p) || b.runFrom(p, atira.position());
    }

    private PathSearch.Goal cova;
    private BlockPos covaEm;
    /** Spots for a hole it could not get to, or could not dig after all: another one next time. */
    private final Set<Long> covasRuins = new HashSet<>();
    private int semCovaAte;

    /** Not here, but close by there is ground for a hole, away from them: walks there. False when there is none. */
    private boolean vaiCavar(ServerPlayer p) {
        if (cova != null) {
            if (b.nav.indoPara(cova) && b.nav.tick(p) == Nav.St.WORKING) return true;
            cova = null;
            covasRuins.add(covaEm.asLong()); // if it digs there, that does not matter any more
            semTocaAte = 0;
            semCovaAte = b.tickCount + 20;
            return true; // there: the next tick digs, or finds that it cannot
        }
        if (b.tickCount < semCovaAte) return false;
        semCovaAte = b.tickCount + 200;
        World w = new World(p.level());
        BlockPos c = p.blockPosition(), melhor = null;
        double md = Double.MAX_VALUE;
        for (BlockPos q : BlockPos.betweenClosed(c.offset(-10, -3, -10), c.offset(10, 3, 10))) {
            double d = q.distSqr(c);
            if (d >= md || covasRuins.contains(q.asLong()) || !w.standable(q.getX(), q.getY(), q.getZ()) || w.water(q.getX(), q.getY(), q.getZ())) continue;
            boolean longe = vistos.stream().filter(v -> v.m.isAlive()).allMatch(v -> v.m.distanceToSqr(Vec3.atBottomCenterOf(q)) > 36
                    && Esconderijo.desvio(p.getX(), p.getZ(), q.getX() + 0.5, q.getZ() + 0.5, v.m.getX(), v.m.getZ()) > 5);
            if (!longe || Toca.cabe(p, w, q, 600) == null || vigiado(Vec3.atBottomCenterOf(q)) && !tapado(p, q)) continue;
            md = d;
            melhor = q.immutable();
        }
        if (melhor == null) return false;
        ClaudeCompanion.LOG.info("VAI_CAVAR de={} em={} inimigos={}", Actions.fmt(c), Actions.fmt(melhor), vistos.size());
        fuga = null;
        covaEm = melhor;
        b.nav.go(cova = PathSearch.near(melhor.getX() + 0.5, melhor.getY(), melhor.getZ() + 0.5, 0.5), false);
        return true;
    }

    /** None of those who shoot around, also the ones that have lost it, would see it there. */
    private boolean tapado(ServerPlayer p, BlockPos q) {
        for (Vec3 t : atiradores) for (double h : new double[]{1.62, 0.6})
            if (p.level().clip(new ClipContext(t.add(0, 1.6, 0), new Vec3(q.getX() + 0.5, q.getY() + h, q.getZ() + 0.5), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p)).getType() == HitResult.Type.MISS) return false;
        return true;
    }

    /** Runs to the best place around, out of their reach or their sight, and not past them. */
    private boolean foge(ServerPlayer p) {
        if (fuga != null && b.nav.indoPara(fuga) && b.tickCount < fugaAte && b.nav.tick(p) == Nav.St.WORKING) return true;
        fuga = null;
        if (!exposto(p)) { // far enough: any other place may be nearer to them
            b.nav.stop(p);
            return true;
        }
        if (b.tickCount < semFugaAte) return false;
        semFugaAte = b.tickCount + 40;
        List<Vec3> eles = vistos.stream().filter(v -> v.m.isAlive() && Fight.shooter(v.m)).map(v -> v.m.position()).toList();
        ServerLevel lvl = p.level();
        World w = new World(lvl);
        BlockPos c = p.blockPosition(), melhor = null;
        double nota = -Double.MAX_VALUE;
        for (int i = 0; i < 16; i++) for (int r : new int[]{10, 16, 24, 32}) {
            int x = c.getX() + (int) Math.round(Math.cos(i * Math.PI / 8) * r), z = c.getZ() + (int) Math.round(Math.sin(i * Math.PI / 8) * r);
            for (int k = 0; k <= 10; k++) {
                int y = c.getY() + (k % 2 == 0 ? k / 2 : -(k + 1) / 2);
                if (!w.standable(x, y, z) || w.water(x, y, z) || w.touchesLava(x, y, z)) continue;
                double perto = 64, passa = 64;
                for (Vec3 e : eles) {
                    perto = Math.min(perto, Math.hypot(e.x - x - 0.5, e.z - z - 0.5));
                    passa = Math.min(passa, Esconderijo.desvio(p.getX(), p.getZ(), x + 0.5, z + 0.5, e.x, e.z));
                }
                BlockPos q = new BlockPos(x, y, z);
                double n = Esconderijo.nota(perto, escondido(lvl, p, q), r, passa);
                if (n > nota) {
                    nota = n;
                    melhor = q;
                }
                break;
            }
        }
        if (melhor == null) return false;
        fugaAte = b.tickCount + 200;
        b.nav.go(fuga = PathSearch.near(melhor.getX() + 0.5, melhor.getY(), melhor.getZ() + 0.5, 1.5), false);
        return b.nav.tick(p) == Nav.St.WORKING;
    }

    /** Walks to the nearest cell none of the shooters sees. False when there is none close. */
    private boolean canto(ServerPlayer p) {
        if (indo != null && b.nav.indoPara(indo)) {
            if (b.nav.tick(p) == Nav.St.WORKING) return true;
            indo = null;
        }
        if (b.tickCount - procurouEm < 40) return false;
        procurouEm = b.tickCount;
        ServerLevel lvl = p.level();
        World w = new World(lvl);
        BlockPos c = p.blockPosition(), melhor = null;
        double md = Double.MAX_VALUE;
        for (BlockPos q : BlockPos.betweenClosed(c.offset(-7, -3, -7), c.offset(7, 2, 7))) {
            double d = q.distSqr(c);
            if (d >= md || !w.standable(q.getX(), q.getY(), q.getZ()) || w.water(q.getX(), q.getY(), q.getZ()) || !escondido(lvl, p, q)) continue;
            md = d;
            melhor = q.immutable();
        }
        if (melhor == null) return false;
        b.nav.go(indo = PathSearch.near(melhor.getX() + 0.5, melhor.getY(), melhor.getZ() + 0.5, 0.5), false);
        return b.nav.tick(p) == Nav.St.WORKING;
    }

    private boolean escondido(ServerLevel lvl, ServerPlayer p, BlockPos q) {
        for (Visto v : vistos) {
            if (!Fight.shooter(v.m)) continue;
            for (double h : new double[]{1.62, 0.6}) {
                Vec3 eu = new Vec3(q.getX() + 0.5, q.getY() + h, q.getZ() + 0.5);
                if (lvl.clip(new ClipContext(v.m.getEyePosition(), eu, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p)).getType() == HitResult.Type.MISS) return false;
            }
        }
        return true;
    }

    /** Hidden: eats (the eating reflex) and heals, then goes on, or leaves another way when they still wait outside. */
    private boolean curar(ServerPlayer p) {
        p.zza = 0;
        boolean dentro = noBuraco(p);
        if (exposto(p)) {
            if (p.level().dimension() == net.minecraft.world.level.Level.NETHER) return chega(p, "nether");
            if (dentro && tapa(p)) return true;
            if (++rodadas > RODADAS) return chega(p, "vezes");
            muda(Fase.ESCONDER);
            return esconder(p);
        }
        if (kitAcao != null && b.tasks.hasControl()) {
            kitAcao.cleanup(b, p); // the owner calls
            kitAcao = null;
        }
        if (kitAcao != null && dentro) {
            // Digging for the kit down here: where it stands now is the hole, unless that took it up to the open.
            boolean segue = kit(p);
            if (cercado(p)) buraco = p.blockPosition();
            if (segue) return true;
        }
        if (p.getHealth() < (dentro ? Math.min(p.getMaxHealth(), Math.max(CHEIO, alvoDaCura)) : alvoDaCura) && Bot.canHeal(p) && b.tickCount - desde < CURAR_MAX) return true;
        if (dentro && kitAqui(p)) return true;
        // Quiet for a moment first: they walk up and down.
        if (dentro && (!chance || vistos.isEmpty() && b.tickCount - pazEm < 60 || !podeSair(p, tampa(p)))) return esperar(p);
        if (vistos.isEmpty() || chance) return paz(p);
        if (b.tickCount < esperaAte) return true;
        muda(Fase.SAIR);
        return true;
    }

    /** Walls around it, or a roof: still a hole. */
    private static boolean cercado(ServerPlayer p) {
        World w = new World(p.level());
        BlockPos c = p.blockPosition();
        if (!w.passable(c.getX(), c.getY() + 2, c.getZ())) return true;
        int paredes = 0;
        for (Direction d : Direction.Plane.HORIZONTAL) for (int dy = 0; dy <= 1; dy++)
            if (!w.passable(c.getX() + d.getStepX(), c.getY() + dy, c.getZ() + d.getStepZ())) paredes++;
        return paredes >= 4;
    }

    /** Out of the hole: a new series, or its limit, long past by now, would put it straight back in. */
    private boolean deixaBuraco() {
        serieDesde = b.tickCount;
        muda(Fase.SAIR);
        return true;
    }

    /** Seen from the edge of the hole: a lid, if it has anything for one. */
    private boolean tapa(ServerPlayer p) {
        BlockPos c = p.blockPosition().above(2);
        return p.level().getBlockState(c).canBeReplaced() && Toca.tampar(p, c);
    }

    /** Healed, and they are still around the hole: out by a tunnel when digging is quick, else until they go or the day burns them. */
    private boolean esperar(ServerPlayer p) {
        if (chamado() && tunel == null && podeAbrir(p, tampa(p))) return deixaBuraco(); // the owner calls: no more waiting
        if (tunel == null && (!vistos.isEmpty() || saiPorTunel) && b.tickCount >= semTunelAte) {
            semTunelAte = b.tickCount + 600;
            // Waited long enough: also through stone with bare hands.
            tunel = Tunel.comeca(p, (saiPorTunel ? hostis(p).stream() : vistos.stream().map(v -> v.m)).map(m -> m.position()).toList(), saiPorTunel || b.tickCount - semPazDesde > 2400);
            if (tunel != null) ClaudeCompanion.LOG.info("TUNEL de={} para={} inimigos={}", Actions.fmt(p.blockPosition()), tunel.d.getName(), vistos.size());
        }
        if (descida != null && descer(p) == 0) return true;
        // A hole of two has no roof for a tunnel, and they do not leave: deeper.
        if (tunel == null && esperaDesde >= 0 && b.tickCount - esperaDesde >= 1200 && (b.tickCount - esperaDesde) % 600 == 0 && !hostis(p).isEmpty() && !podeSair(p, tampa(p)) && comecaDescer(p)) return true;
        if (tunel != null) {
            int r = tunel.tick(p);
            buraco = p.blockPosition();
            if (r == 0) return true;
            largaTunel(p);
            if (r > 0) saiPorTunel = false;
            if (r > 0 && podeSair(p, tampa(p))) return deixaBuraco(); // else it waits at the end of it
        }
        if (esperaDesde < 0) {
            esperaDesde = b.tickCount;
            ClaudeCompanion.LOG.info("ESPERA_NO_BURACO em={} vida={} inimigos={} pressa={}", Actions.fmt(p.blockPosition()), Math.round(p.getHealth()), vistos.size(), pressa());
        }
        int faz = b.tickCount - esperaDesde;
        if (faz >= 600 && !avisouEspera) {
            avisouEspera = true;
            b.say(b.rec.ownerName + ", estou escondido num buraco em " + Actions.fmt(p.blockPosition()) + ": não é seguro sair agora (inimigos em volta, ou noite e eu sem arma). Saio assim que der.");
        }
        serieDesde = b.tickCount; // waiting in here is not running about: the first arrow into the hole must not end it (SERIE_MAX)
        // Never out into danger, not even for what it dropped: only the limit of all of it together ends this wait (fazer).
        if (semPazDesde < 0) semPazDesde = b.tickCount;
        if (!podeSair(p, tampa(p))) return true;
        boolean dia = p.level().getOverworldClockTime() % 24000 < 12500;
        if (faz > (pressa() || dia ? 1200 : 12000)) return deixaBuraco();
        return true;
    }

    private void largaTunel(ServerPlayer p) {
        if (tunel != null) tunel.larga(p);
        tunel = null;
    }

    /** With them outside: what of the kit can be done without leaving the hole (stone from its walls, crafting). */
    private boolean kitAqui(ServerPlayer p) {
        if (!armar && b.tickCount < kitDeNovo || !temTrabalho() || !b.firme() || b.tickCount < kitEspera) return false;
        JsonObject a = daToca(p);
        if (a == null) {
            kitEspera = b.tickCount + 100;
            return false;
        }
        if (!armar) {
            armar = true;
            comecaKit();
        }
        return kit(p);
    }

    private boolean paz(ServerPlayer p) {
        larga(p);
        buraco = null;
        fase = Fase.NADA;
        // Caught with nothing in its hands: that will happen again until it has something.
        if (!armar && faltaKit(p) && b.tickCount >= kitDeNovo) {
            armar = true;
            comecaKit();
        }
        return false;
    }

    /** Away from who waits outside, digging if need be, and never past them. */
    private boolean sair(ServerPlayer p) {
        if (noBuraco(p) && !podeSair(p, tampa(p))) { // somebody came while it was opening: not one more block
            b.nav.stop(p);
            tapa(p);
            muda(Fase.CURAR);
            return true;
        }
        if (vistos.isEmpty() || chance || atendendo(p)) return paz(p);
        if (b.tickCount - desde > SAIR_MAX) return chega(p, "saida");
        if (exposto(p) && (p.hurtTime > 0 || Fight.shooterAiming(p) != null)) {
            b.nav.stop(p);
            if (++rodadas > RODADAS) return chega(p, "vezes");
            muda(Fase.ESCONDER);
            return true;
        }
        if (indo == null) {
            Vec3 m = vistos.get(0).m.position();
            indo = PathSearch.away(m.x, m.y, m.z, 26);
        }
        if (!b.nav.indoPara(indo)) b.nav.go(indo, true);
        Nav.St st = b.nav.tick(p);
        if (st == Nav.St.WORKING) return true;
        if (st == Nav.St.ARRIVED) return paz(p);
        // No way out but past them: ten more seconds in here, in a hole when there is ground for one.
        b.nav.stop(p);
        if (++rodadas > RODADAS) return chega(p, "sem saida");
        muda(noBuraco(p) ? Fase.CURAR : Fase.ESCONDER);
        esperaAte = b.tickCount + 200;
        return true;
    }

    /**
     * A hole in natural ground, three deep with a lid: with bare hands in dirt it takes three seconds, and the dirt is the
     * lid. In stone with bare hands nothing comes out for a lid, and it is two deep (Esconderijo.fundo).
     */
    private static final class Toca {
        private final BlockPos at;
        private int fundo, maximo;
        /** The third block may still be dug, when the lid does not go on at two. */
        private boolean maisUm;
        /** Ticks until it is closed in there, and until its eyes are under the edge. */
        final int tempo, some;
        private Body.Digger digger;
        private int ticks, espera;

        private Toca(BlockPos at, int fundo, int some, int tempo) {
            this.at = at;
            this.some = some;
            this.tempo = tempo + 20;
            this.fundo = fundo;
            this.maximo = tempo * 3 / 2 + 100;
        }

        /** limite: ticks until its eyes must be under the edge. Null when it does not fit here: too hard, somebody's ground, water, sand, or a cave beside or below. */
        static Toca comeca(ServerPlayer p, int limite) {
            return !p.onGround() || p.isInWater() ? null : cabe(p, new World(p.level()), p.blockPosition(), limite);
        }

        /** Three deep whatever it takes. False when the third may not be dug. */
        boolean tres() {
            if (fundo == 2 && !maisUm) return false;
            if (fundo == 2) maximo += 300;
            fundo = 3;
            maisUm = false;
            return true;
        }

        /** The same, for somebody standing at a. */
        static Toca cabe(ServerPlayer p, World w, BlockPos a, int limite) {
            int um = tempo(p, w, a.below()), dois = um < 0 ? -1 : tempo(p, w, a.below(2));
            if (dois < 0 || um + dois + 20 > limite) return null;
            int tres = w.floor(a.getX(), a.getY() - 4, a.getZ()) ? tempo(p, w, a.below(3)) : -1, fundo = Esconderijo.fundo(um, dois, tres, Inv.count(p, Inv.JUNK));
            if (!w.floor(a.getX(), a.getY() - fundo - 1, a.getZ())) return null;
            Toca t = new Toca(a.immutable(), fundo, um + dois + 20, um + dois + (fundo == 3 ? tres : 0));
            t.maisUm = fundo == 2 && tres > 0;
            return t;
        }

        /** Ticks to dig this cell of the hole, -1 when it may not be one. */
        private static int tempo(ServerPlayer p, World w, BlockPos c) {
            if (!w.diggable(c.getX(), c.getY(), c.getZ(), false) || w.state(c).getBlock() instanceof net.minecraft.world.level.block.FallingBlock) return -1;
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos v = c.relative(d);
                if (w.passable(v.getX(), v.getY(), v.getZ()) || w.water(v.getX(), v.getY(), v.getZ())) return -1;
            }
            return Inv.breakTicks(p, w.state(c), w.state(c).getDestroySpeed(p.level(), c));
        }

        /** Ticks until its eyes are under the edge. */
        int resta(ServerPlayer p) {
            World w = new World(p.level());
            int t = 0;
            for (int i = 1; i <= 2; i++) {
                BlockPos c = at.below(i);
                if (!w.passable(c.getX(), c.getY(), c.getZ())) t += Inv.breakTicks(p, w.state(c), w.state(c).getDestroySpeed(p.level(), c));
            }
            return digger == null ? t : Math.max(0, t - digger.ticks());
        }

        /** 1 inside with the lid on (or no block for one), 0 working, -1 it does not work out. */
        int tick(ServerPlayer p) {
            double dx = at.getX() + 0.5 - p.getX(), dz = at.getZ() + 0.5 - p.getZ(), d = Math.hypot(dx, dz);
            if (++ticks > maximo || d > 1.2) {
                larga(p);
                return -1;
            }
            if (digger != null) {
                int r = digger.tick(p, new StringBuilder());
                if (r == 0) return 0;
                digger = null;
                if (r < 0) return -1;
            }
            // In the middle, or the edge of the block beside holds it up.
            if (d > 0.15) {
                Body.anda(p, dx / d * 0.5, dz / d * 0.5);
                if (d > 0.19) return 0;
            }
            World w = new World(p.level());
            for (int i = 1; i <= fundo; i++) {
                BlockPos c = at.below(i);
                if (w.passable(c.getX(), c.getY(), c.getZ())) continue;
                if (p.getY() > at.getY() - i + 1.1) return 0; // still falling to it
                digger = new Body.Digger(c);
                return 0;
            }
            if (p.getY() > at.getY() - fundo + 0.1) return 0;
            if (Inv.count(p, Inv.JUNK) == 0) return ++espera > 20 ? 1 : 0; // the dirt it dug is about to be picked up
            if (tampar(p, at.below(fundo - 2))) return 1;
            if (++espera <= (maisUm ? 30 : 40)) return 0; // the drop of the second block takes a moment to reach the bag
            if (!maisUm) return 1;
            maisUm = false;
            espera = 0;
            fundo = 3;
            maximo += 300;
            return 0;
        }

        /**
         * The lid. Two deep it is level with the ground, with nothing beside it: a block on the ground next to it goes first
         * and holds it (world 1, 8b: shot from 17 to 2 in a hole without one).
         */
        static boolean tampar(ServerPlayer p, BlockPos c) {
            ServerLevel lvl = p.level();
            if (Inv.count(p, Inv.JUNK) == 0) return false;
            boolean apoio = false;
            for (Direction d : Direction.values()) apoio |= d != Direction.DOWN && !lvl.getBlockState(c.relative(d)).getCollisionShape(lvl, c.relative(d)).isEmpty();
            if (!apoio) {
                if (Inv.count(p, Inv.JUNK) < 2) return false;
                for (Direction d : Direction.Plane.HORIZONTAL) {
                    BlockPos v = c.relative(d);
                    if (lvl.getBlockState(v.below()).getCollisionShape(lvl, v.below()).isEmpty()) continue;
                    Inv.prepararColoca("apoio da tampa", Inv.holdEntulho(p));
                    if (Body.place(p, v) == null) break;
                }
            }
            Inv.prepararColoca("tampa", Inv.holdEntulho(p));
            return Body.place(p, c) == null;
        }

        void larga(ServerPlayer p) {
            if (digger != null && p != null) digger.cancel(p);
            digger = null;
        }
    }

    /** A way out from under them: from the bottom of the hole, away from where they stand, still under the ground. */
    private static final class Tunel {
        private static final int COMPRIDO = 12, BASTA = 5, POR_BLOCO = 40, NA_MAO = 160;
        final Direction d;
        private final BlockPos de;
        private int feitos, ticks;
        private Body.Digger digger;

        /** At most this many ticks for a block. */
        private final int porBloco;

        private Tunel(BlockPos de, Direction d, int porBloco) {
            this.de = de;
            this.d = d;
            this.porBloco = porBloco;
        }

        /** Null when digging here is slow, or every way soon comes to a cave, water, lava or somebody's blocks. */
        static Tunel comeca(ServerPlayer p, List<Vec3> eles, boolean devagar) {
            int porBloco = devagar ? NA_MAO : POR_BLOCO;
            World w = new World(p.level());
            BlockPos de = p.blockPosition();
            double mx = eles.stream().mapToDouble(e -> e.x).average().orElse(p.getX()), mz = eles.stream().mapToDouble(e -> e.z).average().orElse(p.getZ());
            List<Direction> l = new ArrayList<>(Direction.Plane.HORIZONTAL.stream().toList());
            l.sort(java.util.Comparator.comparingDouble(x -> x.getStepX() * (mx - p.getX()) + x.getStepZ() * (mz - p.getZ())));
            for (Direction x : l) {
                boolean da = true;
                for (int i = 1; i <= BASTA && da; i++) da = cabe(p, w, de.relative(x, i), porBloco);
                if (da) return new Tunel(de, x, porBloco);
            }
            return null;
        }

        /** Both cells can be dug, quickly, with ground under them and a roof over them. */
        private static boolean cabe(ServerPlayer p, World w, BlockPos c, int porBloco) {
            if (!w.floor(c.getX(), c.getY() - 1, c.getZ())) return false;
            BlockPos teto = c.above(2);
            if (w.passable(teto.getX(), teto.getY(), teto.getZ()) || w.state(teto) == null || w.state(teto).getBlock() instanceof net.minecraft.world.level.block.FallingBlock) return false;
            for (BlockPos q : new BlockPos[]{c, c.above()}) {
                if (!w.diggable(q.getX(), q.getY(), q.getZ(), false) || Inv.breakTicks(p, w.state(q), w.state(q).getDestroySpeed(p.level(), q)) > porBloco) return false;
                for (Direction v : Direction.values()) if (w.water(q.getX() + v.getStepX(), q.getY() + v.getStepY(), q.getZ() + v.getStepZ())) return false;
            }
            return true;
        }

        /** 1 far enough, 0 working, -1 it does not work out. */
        int tick(ServerPlayer p) {
            if (++ticks > (porBloco > POR_BLOCO ? 4000 : 1500)) return feitos >= BASTA ? 1 : -1;
            if (digger != null) {
                int r = digger.tick(p, new StringBuilder());
                if (r == 0) return 0;
                digger = null;
                if (r < 0) return feitos >= BASTA ? 1 : -1;
            }
            BlockPos c = de.relative(d, feitos);
            double dx = c.getX() + 0.5 - p.getX(), dz = c.getZ() + 0.5 - p.getZ(), falta = Math.hypot(dx, dz);
            if (falta > 2.5 || Math.abs(p.getY() - c.getY()) > 1) return -1;
            if (falta > 0.25) {
                Body.anda(p, dx / falta * 0.6, dz / falta * 0.6);
                return 0;
            }
            if (feitos >= COMPRIDO) return 1;
            World w = new World(p.level());
            BlockPos n = c.relative(d), cabeca = n.above();
            boolean abertoN = w.passable(n.getX(), n.getY(), n.getZ()), abertoC = w.passable(cabeca.getX(), cabeca.getY(), cabeca.getZ());
            if (!abertoN && !abertoC && !cabe(p, w, n, porBloco)) return feitos >= BASTA ? 1 : -1;
            if (!abertoC) digger = new Body.Digger(cabeca);
            else if (!abertoN) digger = new Body.Digger(n);
            else feitos++;
            return 0;
        }

        void larga(ServerPlayer p) {
            if (digger != null && p != null) digger.cancel(p);
            digger = null;
        }
    }

    // ---- Something in its hands

    private static final int KIT_MAX = 3600, PASSO_MAX = 1800, KIT_PAUSA = 6000, KIT_TOTAL = 24000;
    /** It lacks a pickaxe or a weapon and gets them as soon as there is work to go on with. */
    private boolean armar;
    private int armarDesde, armarInicio, kitDeNovo, kitEspera, comidaDeNovo;
    private Action kitAcao;
    private String kitPasso = "";
    private final Map<String, Integer> tentou = new HashMap<>();

    private void comecaKit() {
        armarDesde = -1;
        armarInicio = b.tickCount;
        kitEspera = 0;
        tentou.clear();
        kitPasso = "";
    }

    private static boolean picareta(ServerPlayer p) {
        return Inv.find(p, s -> s.is(ItemTags.PICKAXES)) >= 0;
    }

    private static boolean faltaKit(ServerPlayer p) {
        return !picareta(p) || Fight.weaponName(p) == null;
    }

    private boolean daqui(JsonObject a) {
        if (!Set.of("pedra", "blocos", "picareta", "picareta_de_pedra", "espada", "espada_de_madeira", "escudo").contains(kitPasso)) return false;
        return !a.get("_").getAsString().equals("craft") || tentou.getOrDefault("madeira", 0) < 3; // else there is nothing to make it of
    }

    /** The next thing it can do without leaving its hole, by digging: the kit first, then stone, and the coal and iron buried close by. Null: nothing. */
    private JsonObject daToca(ServerPlayer p) {
        JsonObject a = proximo(p);
        if (a != null && daqui(a)) return a;
        if (!picareta(p)) return null;
        if (Inv.count(p, Inv.JUNK) < 16 && pode("blocos")) return pedido("mine", "block", "minecraft:stone", 8);
        World w = new World(p.level());
        for (var m : List.of(java.util.Map.entry("carvao", net.minecraft.world.level.block.Blocks.COAL_ORE), java.util.Map.entry("ferro", net.minecraft.world.level.block.Blocks.IRON_ORE))) {
            // Only what no cave touches: the way there is its own tunnel.
            if (!RequisitosJogo.temFerramenta(p, m.getValue().defaultBlockState()) || Actions.findBlocks(p, s -> s.is(m.getValue()), 4, 4, null).stream().allMatch(c -> abreCaverna(w, c, p))) continue;
            if (pode(m.getKey())) return pedido("mine", "block", Inv.id(m.getValue()), 1);
        }
        return null;
    }

    private boolean kit(ServerPlayer p) {
        if (armarDesde < 0) armarDesde = b.tickCount;
        if (kitAcao != null && kitPasso.equals("descer") && !kitPos.contains(descendo)) {
            kitAcao.cleanup(b, p); // gone, or somebody else's block by now
            kitAcao = null;
        }
        if (kitAcao != null) {
            kitAcao.ticks++;
            Body.tarefaAtual = 0;
            kitAnda = true;
            try {
                kitAcao.tick(b, p);
            } finally {
                kitAnda = false;
            }
            if (!kitAcao.done() && kitAcao.ticks > PASSO_MAX) kitAcao.fail("took too long");
            if (!kitAcao.done()) return true;
            kitAcao.cleanup(b, p);
            ClaudeCompanion.LOG.info("KIT_PASSO {} {} {}", kitPasso, kitAcao.failed ? "falhou" : "feito", kitAcao.result());
            // Done or not, three times the same step is enough.
            // With somebody who shoots around it is no wonder it failed: that does not count, it waits and tries again.
            if (kitAcao.failed && !atiradores.isEmpty()) kitEspera = b.tickCount + 200;
            else tentou.merge(kitPasso, kitAcao.failed ? 2 : 1, Integer::sum);
            kitAcao = null;
            if (kitPasso.equals("descer")) kitPos.remove(descendo);
        }
        if (!b.firme()) return true; // the next step is chosen from where it stands
        if (b.tickCount < kitEspera) return fase == Fase.NADA;
        limpaKitPos(p);
        JsonObject a = b.tickCount - armarDesde > KIT_MAX ? null : fase != Fase.NADA ? daToca(p) : proximo(p);
        // Down in its hole, with them outside: the rest later.
        if (fase != Fase.NADA && a == null) return false;
        if (a != null) {
            if (fase != Fase.NADA && a.get("_").getAsString().equals("mine")) a.addProperty("radius", 4); // down in its hole
            kitAcao = BotTools.actionForTask(b, a.get("_").getAsString(), a);
            if (kitAcao == null) tentou.merge(kitPasso, 9, Integer::sum);
            return true;
        }
        // What a step cut short left standing comes down, from the top.
        if (!kitPos.isEmpty() && b.tickCount - armarDesde <= KIT_MAX + 600) {
            descendo = java.util.Collections.max(kitPos, java.util.Comparator.comparingInt(l -> BlockPos.getY(l)));
            kitPasso = "descer";
            kitAcao = new Actions.BreakAt(BlockPos.of(descendo)).noBuild();
            return true;
        }
        kitPos.clear();
        armar = false;
        kitDeNovo = b.tickCount + (faltaKit(p) && !atiradores.isEmpty() ? 600 : KIT_PAUSA);
        b.nav.stop(p);
        ClaudeCompanion.LOG.info("KIT {} picareta={} arma={} blocos={} em {}t", faltaKit(p) ? "incompleto" : "pronto", picareta(p), Fight.weaponName(p), Inv.count(p, Inv.JUNK), b.tickCount - armarDesde);
        return false;
    }

    /** What the mining of the kit put down to climb or cross: its next mining takes it down (Actions.Mine), or the end of the kit. */
    private final Set<Long> kitPos = new HashSet<>();
    private final Set<Long> kitPosLido = java.util.Collections.unmodifiableSet(kitPos);
    private String kitDim = "";
    private boolean kitAnda;
    private long descendo;

    /** Told by Body.place about each block no task put down. */
    void colocou(BlockPos pos) {
        if (kitAnda && kitAcao instanceof Actions.Mine) kitPos.add(pos.asLong());
    }

    void semCredito(long pos) {
        kitPos.remove(pos);
    }

    Set<Long> colocadosDoKit(Action a) {
        return a == kitAcao ? kitPosLido : Set.of();
    }

    /** Gone already, or left too far behind to go back for. */
    private void limpaKitPos(ServerPlayer p) {
        String dim = p.level().dimension().identifier().toString();
        if (!dim.equals(kitDim)) kitPos.clear();
        kitDim = dim;
        kitPos.removeIf(l -> {
            BlockPos q = BlockPos.of(l);
            return q.distSqr(p.blockPosition()) > 32 * 32 || p.level().getBlockState(q).isAir();
        });
    }

    private static JsonObject pedido(String acao, String chave, String valor, int n) {
        JsonObject o = new JsonObject();
        o.addProperty("_", acao);
        o.addProperty(chave, valor);
        o.addProperty("count", n);
        if (acao.equals("mine")) o.addProperty("radius", 48);
        return o;
    }

    /** Is this step still worth trying? */
    private boolean pode(String passo) {
        kitPasso = passo;
        return tentou.getOrDefault(passo, 0) < 3;
    }

    /** The next thing to get, the quickest way with what is around; null when it has all it can get. */
    private JsonObject proximo(ServerPlayer p) {
        int tabuas = Inv.count(p, s -> s.is(ItemTags.LOGS)) * 4 + Inv.count(p, s -> s.is(ItemTags.PLANKS)), varas = Inv.count(p, s -> s.is(Items.STICK));
        int pedra = Inv.count(p, s -> s.is(ItemTags.STONE_TOOL_MATERIALS));
        boolean pic = picareta(p), picBoa = Inv.find(p, s -> s.is(ItemTags.PICKAXES) && !s.is(Items.WOODEN_PICKAXE)) >= 0, arma = Fight.weaponName(p) != null;
        int mesa = Inv.find(p, s -> s.is(Items.CRAFTING_TABLE)) >= 0 || Actions.nearestTable(p, 24) != null ? 0 : 4;
        if (!pic || !arma) {
            // Handles and the table; the pickaxe itself of wood when there is no stone for it, and a better one after it.
            int querVaras = (pic ? 0 : pedra >= 3 ? 2 : 4) + (arma ? 0 : 1);
            int faltaVaras = Math.max(0, querVaras - varas);
            int falta = mesa + (faltaVaras + 3) / 4 * 2 + (pic || pedra >= 3 ? 0 : 3) - tabuas;
            if (falta > 0 && pode("madeira")) return pedido("mine", "block", "#minecraft:logs", (falta + 3) / 4);
        }
        if (!pic && pode("picareta")) return pedido("craft", "item", pedra >= 3 ? "minecraft:stone_pickaxe" : "minecraft:wooden_pickaxe", 1);
        if (!arma) {
            int querPedra = 2 + (picBoa ? 0 : 3);
            if (pic && pedra < querPedra && pode("pedra")) return pedido("mine", "block", "minecraft:stone", querPedra - pedra);
            if (pedra >= 2 && pode("espada")) return pedido("craft", "item", "minecraft:stone_sword", 1);
            if (pode("espada_de_madeira")) return pedido("craft", "item", "minecraft:wooden_sword", 1);
        }
        if (pic && !picBoa && pedra >= 3 && tabuas + 2 * varas >= 4 && pode("picareta_de_pedra")) return pedido("craft", "item", "minecraft:stone_pickaxe", 1);
        // It was an arrow, and there is iron to spare for a shield. Iron a task counts on stays where it is.
        if (flecha && Config.botUseShield && Inv.find(p, s -> s.is(Items.SHIELD)) < 0 && !Fight.hasShield(p) && tabuas >= 6 + mesa) {
            var reservado = Inv.protegido(p);
            if (Inv.count(p, s -> s.is(Items.IRON_INGOT) && !reservado.test(s)) >= 1 && pode("escudo")) return pedido("craft", "item", "minecraft:shield", 1);
        }
        if (faltaComida(p) && pode("comida") && caca(p)) {
            JsonObject o = pedido("attack", "target", "food", 1);
            o.addProperty("so_selvagem", 1);
            return o;
        }
        // Blocks to hide behind and to bridge with; not while what it dropped grows old.
        boolean pressa = fins.values().stream().anyMatch(f -> !f.largado && f.idade > 2400 && f.idade < ItensDaMorte.DURA);
        if (pic && !pressa && Inv.count(p, Inv.JUNK) < 8 && pode("blocos")) return pedido("mine", "block", "minecraft:stone", 8);
        return null;
    }

    private static boolean faltaComida(ServerPlayer p) {
        return p.getFoodData().getFoodLevel() <= 14 && Actions.Eat.bestFood(p, null, Actions.Eat.mayEatBad(p)) < 0;
    }

    /** A wild animal for meat close by (Caca: in doubt, no). */
    private boolean caca(ServerPlayer p) {
        return Caca.quantos(b, p, PlanoItens.CARNE, 32) > 0;
    }
}
