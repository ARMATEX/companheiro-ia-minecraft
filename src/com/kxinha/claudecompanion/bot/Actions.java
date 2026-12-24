package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import com.kxinha.claudecompanion.Config;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** The bot's actions. Each one is ticked on the server thread until it reports ok or fail. */
final class Actions {
    private Actions() {}

    static String fmt(BlockPos b) {
        return b.getX() + " " + b.getY() + " " + b.getZ();
    }

    static String here(ServerPlayer p) {
        return fmt(p.blockPosition());
    }

    // World queries

    /** Matching blocks in loaded chunks around the bot, nearest first, at most max. */
    static List<BlockPos> findBlocks(ServerPlayer p, Predicate<BlockState> f, int radius, int max, Set<Long> skip) {
        ServerLevel lvl = p.level();
        BlockPos c = p.blockPosition();
        int r2 = radius * radius;
        int minY = Math.max(lvl.getMinY(), c.getY() - radius), maxY = Math.min(lvl.getMaxY(), c.getY() + radius);
        int cx0 = (c.getX() - radius) >> 4, cz0 = (c.getZ() - radius) >> 4;
        // The nearest sections first: once there are enough, the rest is farther and is not even read.
        record Secao(long dist, LevelChunkSection s, int cx, int baseY, int cz) {}
        List<Secao> secoes = new ArrayList<>();
        for (int cx = cx0; cx <= (c.getX() + radius) >> 4; cx++) {
            for (int cz = cz0; cz <= (c.getZ() + radius) >> 4; cz++) {
                LevelChunk ch = lvl.getChunkSource().getChunkNow(cx, cz);
                if (ch == null) continue;
                LevelChunkSection[] secs = ch.getSections();
                for (int i = 0; i < secs.length; i++) {
                    if (secs[i] == null || secs[i].hasOnlyAir()) continue;
                    int baseY = ch.getSectionYFromSectionIndex(i) << 4;
                    if (baseY + 15 < minY || baseY > maxY) continue;
                    long dx = MaisPerto.fora(c.getX(), cx << 4, (cx << 4) + 15), dy = MaisPerto.fora(c.getY(), baseY, baseY + 15), dz = MaisPerto.fora(c.getZ(), cz << 4, (cz << 4) + 15);
                    if (dx * dx + dy * dy + dz * dz <= r2) secoes.add(new Secao(dx * dx + dy * dy * 2 + dz * dz, secs[i], cx, baseY, cz));
                }
            }
        }
        secoes.sort((a, b) -> Long.compare(a.dist, b.dist));
        MaisPerto perto = new MaisPerto(max);
        for (Secao q : secoes) {
            if (!perto.cabe(q.dist)) break;
            if (!q.s.maybeHas(f)) continue;
            for (int y = 0; y < 16; y++) {
                int wy = q.baseY + y;
                if (wy < minY || wy > maxY) continue;
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int wx = (q.cx << 4) + x, wz = (q.cz << 4) + z;
                        long dx = wx - c.getX(), dy = wy - c.getY(), dz = wz - c.getZ();
                        long d2 = dx * dx + dy * dy * 2 + dz * dz;
                        if (dx * dx + dy * dy + dz * dz > r2 || !perto.cabe(d2) || !f.test(q.s.getBlockState(x, y, z))) continue;
                        long key = BlockPos.asLong(wx, wy, wz);
                        if (skip != null && skip.contains(key)) continue;
                        // Ties as before: by chunk, then height, z and x.
                        long ordem = ((((long) (q.cx - cx0) << 8 | q.cz - cz0) << 16 | wy - lvl.getMinY()) << 4 | z) << 4 | x;
                        perto.poe(d2, ordem, key);
                    }
                }
            }
        }
        List<BlockPos> out = new ArrayList<>();
        for (long l : perto.lista()) out.add(BlockPos.of(l));
        return out;
    }

    static BlockPos nearestTable(ServerPlayer p, int radius) {
        List<BlockPos> l = tables(p, radius, 1);
        return l.isEmpty() ? null : l.get(0);
    }

    private static List<BlockPos> tables(ServerPlayer p, int radius, int max) {
        Bot b = BotManager.botDe(p.getUUID());
        if (b == null || !b.viver.barraAlgo(p)) return findBlocks(p, MESA, radius, max, null);
        return findBlocks(p, MESA, radius, 64, null).stream().filter(c -> b.viver.barrado(p, c) == null).limit(max).toList(); // another one instead
    }

    static final Predicate<BlockState> MESA = s -> s.getBlock() instanceof CraftingTableBlock
            || BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath().contains("crafting_table") || BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath().endsWith("_workbench");

    static Predicate<BlockState> furnaces() {
        return s -> s.getBlock() instanceof AbstractFurnaceBlock;
    }

    /** A free spot next to the bot where a block can be placed and later reached. */
    static BlockPos freeSpot(ServerPlayer p) {
        World w = new World(p.level());
        return Posto.vaga(w, Nav.feet(w, p), p.getBoundingBox(), true, Set.of());
    }

    /** Places a block from the inventory next to the bot. Returns the position or null with why filled. */
    static BlockPos placeNearby(ServerPlayer p, Predicate<ItemStack> item, StringBuilder why) {
        if (!Inv.hold(p, item)) {
            why.append("I do not have it");
            return null;
        }
        BlockPos spot = freeSpot(p);
        if (spot == null) {
            why.append("no free spot to place it");
            return null;
        }
        String err = Body.place(p, spot);
        if (err != null) {
            why.append(err);
            return null;
        }
        return spot;
    }

    static boolean teleportNear(ServerPlayer p, ServerPlayer target) {
        ServerLevel lvl = target.level();
        World w = new World(lvl);
        BlockPos o = target.blockPosition();
        double yaw = Math.toRadians(target.getYRot());
        int bx = (int) Math.round(Math.sin(yaw) * 2), bz = (int) Math.round(-Math.cos(yaw) * 2);
        int[][] offs = {{bx, bz}, {2, 0}, {-2, 0}, {0, 2}, {0, -2}, {1, 1}, {-1, -1}, {1, -1}, {-1, 1}, {1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] off : offs) {
            for (int dy = 1; dy >= -2; dy--) {
                int x = o.getX() + off[0], y = o.getY() + dy, z = o.getZ() + off[1];
                if (w.standable(x, y, z) && !w.water(x, y, z)) {
                    com.kxinha.claudecompanion.Mc.teleport(p, lvl, x + 0.5, y, z + 0.5, target.getYRot(), 0f);
                    p.fallDistance = 0;
                    return true;
                }
            }
        }
        com.kxinha.claudecompanion.Mc.teleport(p, lvl, target.getX(), target.getY(), target.getZ(), target.getYRot(), 0f);
        p.fallDistance = 0;
        return true;
    }

    static Entity entity(ServerPlayer p, UUID id) {
        return id == null ? null : p.level().getEntity(id);
    }

    // Movement

    static final class GoTo extends Action {
        private final Vec3 target;
        private final UUID follow;
        private final double range;
        private final boolean anyHeight;
        private Vec3 goalAt;

        GoTo(Vec3 target, UUID follow, double range) {
            this(target, follow, range, false);
        }

        /** anyHeight: only x and z matter, for far places where the ground height is unknown. */
        GoTo(Vec3 target, UUID follow, double range, boolean anyHeight) {
            super("go_to");
            this.target = target;
            this.follow = follow;
            this.range = range;
            this.anyHeight = anyHeight;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            Vec3 t = target;
            if (follow != null) {
                Entity e = entity(p, follow);
                if (e == null) {
                    fail("lost track of the target");
                    return;
                }
                t = e.position();
                if (p.position().distanceTo(t) <= range + 0.3) {
                    ok("next to " + e.getName().getString() + " at " + here(p));
                    return;
                }
            }
            if (goalAt == null || (follow != null && goalAt.distanceTo(t) > 2.5) || b.nav.state() == Nav.St.IDLE) {
                b.nav.go(anyHeight ? PathSearch.nearXZ(t.x, t.z, range) : PathSearch.near(t.x, t.y, t.z, range), true);
                if (follow == null) b.nav.destinoFixo();
                goalAt = t;
            }
            Nav.St st = b.nav.tick(p);
            double left = anyHeight ? Math.hypot(t.x - p.getX(), t.z - p.getZ()) : p.position().distanceTo(t);
            status = String.format(Locale.ROOT, "%.0f blocks to go", left);
            if (st == Nav.St.ARRIVED) ok("arrived, now at " + here(p));
            else if (st == Nav.St.FAILED) fail("could not get there (" + b.nav.error + "), stopped at " + here(p));
        }
    }

    static final class Follow extends Action {
        private final UUID target;
        private final double dist;
        private Vec3 goalAt;
        private int cooldown;
        private int fails;
        private boolean toldLost;

        Follow(UUID target, double dist) {
            super("follow");
            this.target = target;
            this.dist = dist;
        }

        @Override
        boolean endless() {
            return true;
        }

        UUID target() {
            return target;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            ServerPlayer o = b.server.getPlayerList().getPlayer(target);
            if (o == null || o.isSpectator()) {
                status = "waiting, they are not here";
                b.nav.stop(p);
                return;
            }
            String name = o.getGameProfile().name();
            status = name;
            String tp = Config.botTeleport;
            boolean far = tp.equals("far");
            if (o.level() != p.level()) {
                b.nav.stop(p);
                if (far || tp.equals("dimension")) {
                    teleportNear(p, o);
                } else {
                    status = name + ", who is in another dimension, waiting here";
                    if (!toldLost) {
                        toldLost = true;
                        b.session.event(name + " went to " + o.level().dimension().identifier()
                                + ". You do not teleport, so you stay here unless you walk through a portal yourself.", false);
                    }
                }
                return;
            }
            double d = p.distanceTo(o);
            if (far && d > Config.botTeleportDistance) {
                b.nav.stop(p);
                teleportNear(p, o);
                return;
            }
            if (d <= dist + 0.5) {
                if (b.nav.state() == Nav.St.WORKING) b.nav.stop(p);
                Body.lookAt(p, o);
                fails = 0;
                toldLost = false;
                return;
            }
            if (cooldown > 0) {
                cooldown--;
                return;
            }
            if (b.nav.state() != Nav.St.WORKING || goalAt == null || goalAt.distanceTo(o.position()) > 2.0) {
                // Walk around first; dig through natural blocks only when that found no way.
                b.nav.go(PathSearch.near(o.getX(), o.getY(), o.getZ(), Math.max(1.5, dist - 0.5)), fails > 0);
                goalAt = o.position();
            }
            Nav.St st = b.nav.tick(p);
            if (st == Nav.St.FAILED) {
                cooldown = 30;
                if (++fails >= 3 && far && d > 10 && o.onGround()) {
                    teleportNear(p, o);
                    fails = 0;
                } else if (fails >= 3) {
                    // Keep trying now and then, it may open up when they move, without burning server time.
                    cooldown = 200;
                    if (!toldLost) {
                        toldLost = true;
                        b.session.event("Could not find a way to walk to " + name + " (" + b.nav.error + "), " + Math.round(d)
                                + " blocks away. Still trying every few seconds.", false);
                    }
                }
            } else if (st == Nav.St.ARRIVED) {
                b.nav.stop(p);
                fails = 0;
            }
        }
    }

    // Blocks

    static final class Mine extends Action implements Action.Recontavel {
        private final Predicate<BlockState> filter;
        private final String what;
        /** Grows only when blocks counted by an earlier action of the same task were lost. */
        private int want;
        private final int radius;
        private final boolean force;
        private final Set<Long> skip = new HashSet<>();
        private int mined;
        private int failures;
        private int phase;
        private BlockPos target;
        private Body.Digger digger;
        private BlockPos lastBroken;
        private int collectTicks;
        private UUID chasing;
        private final List<BlockPos> broken = new ArrayList<>();
        /** Drops it gave up on (only reachable by spending a task's material). */
        private final Set<UUID> desistidos = new HashSet<>();
        /** Placed positions already handed to the takedown (not queued twice). */
        private final Set<Long> desmontados = new HashSet<>();
        private int sweepTicks;
        /** Logs left of trees it started cutting, lowest first: a tree is always cut down whole. */
        private final java.util.ArrayDeque<BlockPos> tree = new java.util.ArrayDeque<>();
        private final Set<Long> treeSeen = new HashSet<>();
        private int treeLogs;
        private boolean fromTree;
        /** Blocks it stood on to reach high logs, bottom first, taken down again afterwards. */
        private final List<BlockPos> pillar = new ArrayList<>();
        private BlockPos stand;
        private int climbTicks;
        private String climbErr = "";

        private final boolean treesOnly;
        private final List<BlockPos> scaffold = new ArrayList<>();
        private BreakAt unpile;
        private BlockPos desmonta;
        private String tail = "";

        private int lavaSkipped;

        Mine(Predicate<BlockState> filter, String what, int want, int radius, boolean force) {
            super("mine");
            this.filter = filter;
            this.what = what;
            this.want = want;
            this.radius = radius;
            this.force = force;
            String w = what.toLowerCase(Locale.ROOT);
            treesOnly = !force && (w.contains("log") || w.contains("stem"));
        }

        @Override
        public int unidades() {
            return mined;
        }

        @Override
        public int pedido() {
            return want;
        }

        /** The task lost (or got back) part of what it had while paused: count from there. */
        @Override
        public void recontar(int feitos, int pedido) {
            perdeu |= pedido - feitos > want - mined;
            mined = feitos;
            want = pedido;
        }

        /** Something was lost since the last search. */
        private boolean perdeu;

        /** About to finish, but what was lost meanwhile left work to do: search again. */
        private boolean faltaDeNovo() {
            boolean falta = perdeu && mined < want;
            perdeu = false;
            if (falta) deNovo();
            return falta;
        }

        private void deNovo() {
            phase = 0;
            sweepTicks = 0;
            varreuDepois = false;
            tail = "";
        }

        /** The sweep after the takedown was done: what it took down fell on the ground too. */
        private boolean varreuDepois;

        /** As a step of a requirement nobody checks the backpack afterwards: this action does, by these items. */
        private Set<String> conferir;
        private int inicioMochila = -1, rodadas, pedidoInicial;

        Mine conferindo(Set<String> itens) {
            conferir = itens == null || itens.isEmpty() ? null : itens;
            pedidoInicial = want;
            return this;
        }

        /** The item in the air no path led to, and until when to wait for it to land before trying again. */
        private UUID noAr;
        private int noArAte;

        private static boolean voando(ItemEntity it) {
            return !it.onGround() && !it.isInWater();
        }

        /** The way to it failed while it was falling: do not search again until it lands (2 s at most). */
        private boolean caindo(ItemEntity it) {
            return it.getUUID().equals(noAr) && ticks < noArAte && voando(it);
        }

        /** The way to this item just failed. True once per item while it is in the air: wait instead of giving it up. */
        private boolean esperarCair(ItemEntity it) {
            if (it.getUUID().equals(noAr) || !voando(it)) return false;
            noAr = it.getUUID();
            noArAte = ticks + 40;
            chasing = null;
            return true;
        }

        /** Mining the last ones from the tower, before taking it down. */
        private boolean noAlto;
        private int rodadasNoAlto;

        /**
         * About to take down its tower or bridge: backpack + blocks still standing + drops it will reach on the ground.
         * Less than asked means drops got stuck out of reach (on leaves half way up): get them here, where the next
         * ones are at hand, instead of coming down short with the rest too high to be seen from below.
         */
        private boolean completaNoAlto(Bot b, ServerPlayer p, ServerLevel lvl) {
            noAlto = false;
            int dePe = 0, base = Integer.MAX_VALUE;
            // Up a tree on a tower of anything: the drops that count lie at its foot, not where some other block of its own is.
            int torre = treesOnly ? torrePerto(p, lvl) : 0;
            for (long l : creditoDe) {
                BlockPos q = BlockPos.of(l);
                if (!filter.test(lvl.getBlockState(q)) && !b.tasks.contaPara(taskId, Inv.id(lvl.getBlockState(q).getBlock().asItem()))) continue;
                dePe++;
                base = Math.min(base, q.getY());
            }
            if (torre > 0) {
                // The lowest of its blocks around here: the tower may have changed column on the way up, over the leaves.
                base = Integer.MAX_VALUE;
                for (long l : creditoDe) {
                    BlockPos q = BlockPos.of(l);
                    if (!lvl.getBlockState(q).isAir() && Math.hypot(q.getX() + 0.5 - p.getX(), q.getZ() + 0.5 - p.getZ()) <= PERTO_DA_TORRE) base = Math.min(base, q.getY());
                }
            }
            if (dePe == 0 && torre == 0 || rodadasNoAlto >= 3 || Inv.freeSlots(p) == 0) return false;
            Set<UUID> vistos = new HashSet<>();
            int noChao = 0;
            for (BlockPos bp : broken)
                for (ItemEntity e : lvl.getEntitiesOfClass(ItemEntity.class, new AABB(bp).inflate(8, 16, 8), ItemEntity::isAlive))
                    if ((e.getY() >= base - 1 && e.getY() <= base + 2 || e.getY() < base && e.onGround() && apoio(lvl, e) == null) && vistos.add(e.getUUID()) && b.tasks.contaPara(taskId, Inv.id(e.getItem().getItem())))
                        noChao += e.getItem().getCount();
            int falta = b.tasks.faltaAntesDeDescer(taskId, dePe, noChao);
            if (falta <= 0) return false;
            rodadasNoAlto++;
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("COMPLETA_NO_ALTO tarefa={} faltam={} de_pe={} no_chao={}", taskId, falta, dePe, noChao);
            noAlto = true;
            want = mined + falta;
            phase = 0;
            sweepTicks = 0;
            return true;
        }

        /** It must fail, but only after taking down what this task left standing. */
        private String falhaNoFim;

        private boolean dePe(ServerLevel lvl) {
            for (long l : creditoDe) if (!desmontados.contains(l) && !lvl.getBlockState(BlockPos.of(l)).isAir()) return true;
            return false;
        }

        /** Nothing left to mine: sweep and take its own blocks down first, then end with this. */
        private void encerrar(String falha, String resto) {
            falhaNoFim = falha;
            tail = resto;
            want = mined;
            rodadasNoAlto = 3;
            sweepTicks = 0;
            varreuDepois = false;
            phase = 4;
        }

        private int naMochila(ServerPlayer p) {
            var bag = Inv.summary(p);
            return conferir.stream().mapToInt(id -> bag.getOrDefault(id, 0)).sum();
        }

        /** About to finish with less in the backpack than asked (a drop was lost): mine the rest, at most 3 times. */
        private boolean faltaNaMochila(ServerPlayer p) {
            if (conferir == null || rodadas >= 3) return false;
            int falta = pedidoInicial - (naMochila(p) - inicioMochila);
            if (falta <= 0) return false;
            rodadas++;
            want = mined + falta;
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("MINERACAO_CONFERIDA requisito={} faltam={} de {} busca o resto", taskId, falta, pedidoInicial);
            deNovo();
            return true;
        }

        /**
         * Blocks it put down to climb that are the very material it mines and still stand. They were broken (and
         * counted) or carried before, and come back when it takes them down, so they are NOT added to the broken ones:
         * that counted them twice (15 broken + 5 of those placed read as 20 and it ended with 15). Only logged.
         */
        private int credito(ServerLevel lvl) {
            int n = 0;
            for (long l : creditoDe) if (filter.test(lvl.getBlockState(BlockPos.of(l)))) n++;
            return n;
        }

        /** The task's list of what it put down (set each tick from the task). */
        private Set<Long> creditoDe = Set.of();
        /** The trunks this task already judged a tree (the task's own set, set each tick). */
        private Set<Long> troncosDaTarefa = new HashSet<>();
        /** Targets whose search ran out of nodes: not before this tick. */
        private final java.util.Map<Long, Long> adiados = new java.util.HashMap<>();
        private final java.util.Map<Long, Integer> esgotados = new java.util.HashMap<>();

        /** Takes the next log off the tree's list: the lowest, and of those of its height one it can hit from here. */
        private BlockPos daArvore(ServerPlayer p, World w) {
            BlockPos pes = Nav.feet(w, p), prox = tree.peekFirst();
            for (BlockPos c : tree) {
                if (c.getY() != prox.getY()) break;
                if (Body.eyeDist(p, c) > 4.3 || !w.state(c).is(net.minecraft.tags.BlockTags.LOGS) || !PathSearch.acerta(w, pes.getX(), pes.getY(), pes.getZ(), c)) continue;
                prox = c;
                break;
            }
            tree.remove(prox);
            return prox;
        }

        /** The log it was at, not broken after all, goes back on the tree's list. */
        private void devolver() {
            if (!fromTree || target == null || tree.contains(target)) return;
            List<BlockPos> l = new ArrayList<>(tree);
            l.add(target);
            l.sort(java.util.Comparator.comparingInt(BlockPos::getY));
            tree.clear();
            tree.addAll(l);
        }

        /** After a pause the bot is somewhere else: pick the target again instead of digging from where it was. */
        @Override
        void resumed() {
            super.resumed();
            // The log it was at goes back on the list, or half a tree would be left.
            if (phase == 1 || phase == 2) devolver();
            if (phase == 11) phase = voltaPara; // taking its tower down (7) goes on where it was, or the rest of it would stay up
            if (phase == 9 || phase == 10) {
                terra.clear(); // what it dug so far is among the drops to pick up
                phase = 0;
            }
            if (phase == 1 || phase == 2 || phase == 3 || phase == 8) phase = 0;
            digger = null;
            chasing = null;
            posicao = null;
            if (!soltos.isEmpty()) esperaChao = ticks + 20;
        }

        /** Only these spots, checked again right before digging; they may touch lava (water over them turns it to stone). */
        private Predicate<BlockPos> so;

        Mine so(Predicate<BlockPos> spots) {
            so = spots;
            return this;
        }

        /** Only plants nobody put there (Caca.solta). */
        private Predicate<BlockPos> solta;

        Mine solta(Predicate<BlockPos> livre) {
            solta = livre;
            return this;
        }

        /** Spots it must leave alone, like the posts of the house it is building. */
        Mine avoid(java.util.Collection<BlockPos> spots) {
            for (BlockPos b : spots) skip.add(b.asLong());
            return this;
        }

        /** A log with natural leaves (or nether wart blocks) above or around it is a tree; one without is part of something built. */
        static boolean treeLog(ServerLevel lvl, BlockPos pos) {
            BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
            for (int dy = 0; dy <= 12; dy++) {
                for (int dx = -2; dx <= 2; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        BlockState s = lvl.getBlockState(m.set(pos.getX() + dx, pos.getY() + dy, pos.getZ() + dz));
                        if (s.is(net.minecraft.tags.BlockTags.WART_BLOCKS)) return true;
                        if (!s.is(net.minecraft.tags.BlockTags.LEAVES)) continue;
                        var prop = net.minecraft.world.level.block.LeavesBlock.PERSISTENT;
                        if (!s.hasProperty(prop) || !s.getValue(prop)) return true;
                    }
                }
            }
            return false;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            // What this task put down lives in the task: never cleared when a new action of it starts.
            Set<Long> colocados = taskId == 0 ? b.viver.colocadosDoKit(this) : b.tasks.colocadosDe(taskId);
            creditoDe = colocados;
            troncosDaTarefa = b.tasks.troncosDe(taskId);
            semColeta = b.tasks.semColetaDe(taskId);
            if (conferir != null && inicioMochila < 0) inicioMochila = naMochila(p);
            snapshot(p);
            status = mined + "/" + want + " " + what;
            ServerLevel lvl = p.level();
            switch (phase) {
                case 0 -> {
                    World tw = new World(lvl);
                    while (!tree.isEmpty() && !lvl.getBlockState(tree.peekFirst()).is(net.minecraft.tags.BlockTags.LOGS)) tree.pollFirst();
                    // Enough: backpack + what it put down to climb (it takes those back on the way down). Stop cutting the tree.
                    if (!tree.isEmpty() && mined >= want) {
                        com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("CREDITO_COLOCADOS tarefa={} quebrados={} colocados_a_recuperar={} pedido={}",
                                taskId, mined, credito(lvl), want);
                        tree.clear();
                    }
                    if (emGrupo() && !tree.isEmpty() && Inv.freeSlots(p) > 0) {
                        // Given up, its own, or touching lava: not part of the job any more.
                        tree.removeIf(c -> !lvl.getBlockState(c).is(net.minecraft.tags.BlockTags.LOGS) || skip.contains(c.asLong())
                                || colocados.contains(c.asLong()) || tw.touchesLava(c.getX(), c.getY(), c.getZ()));
                        if (!tree.isEmpty()) {
                            proximaTora(b, p, lvl, tw);
                            return;
                        }
                    }
                    if (!tree.isEmpty() && Inv.freeSlots(p) > 0) {
                        target = daArvore(p, tw);
                        fromTree = true;
                        grupo = false;
                        // Up on a pillar as before: coming down for a log another one hides would only bring it back up.
                        if (Body.eyeDist(p, target) <= 4.3 && (!pillar.isEmpty() || PathSearch.alcanca(p, target, 4.3))) {
                            b.nav.stop(p);
                            digger = new Body.Digger(target).coletar();
                            phase = 2;
                        } else if (!pillar.isEmpty()) {
                            // Out of reach from up here: come down first, never leave a pillar standing.
                            tree.addFirst(target);
                            phase = 6;
                        } else {
                            b.nav.go(PathSearch.reach(tw, target, 4.2), true);
                            phase = 1;
                        }
                        return;
                    }
                    fromTree = false;
                    if (!pillar.isEmpty()) {
                        phase = 6;
                        return;
                    }
                    int torre = torrePerto(p, lvl);
                    if (emGrupo() && torre > 0 && mined < want && Inv.freeSlots(p) > 0) {
                        // This tree is done and it stands on its own tower: what else is in reach, then down with it here and
                        // now, instead of walking back for it at the end.
                        BlockPos aqui = alvoDaqui(p, lvl, tw);
                        if (aqui != null) {
                            grupo = true;
                            cavar(b, p, aqui);
                            return;
                        }
                        // Never down while there is more of it above, on the list or not: that would only mean building it again.
                        List<BlockPos> acima = acimaDaqui(p, lvl);
                        if (!acima.isEmpty()) {
                            treeSeen.addAll(acima.stream().map(BlockPos::asLong).toList());
                            tree.addAll(acima);
                            proximaTora(b, p, lvl, tw);
                            return;
                        }
                        if (soltarDaFolha(b, p, lvl) || recolherNoAlto(b, p, torre, 0) || soltarDaFolha(b, p, lvl) || desmontarAqui(b, p, lvl)) return;
                    }
                    terraDecidida = desceuPorMaterial = false; // on to another tree
                    if (esperarOuVoltarAoChao(b, p)) return;
                    List<ItemEntity> chao = noChao(p);
                    // From up its tower the last sweep does it, after taking the tower down.
                    if (!chao.isEmpty() && !(treesOnly && so == null && torre > 0) && (mined >= want || Inv.freeSlots(p) == 0)) {
                        recolher(b, p, "fim", chao);
                        return;
                    }
                    if (mined >= want) {
                        phase = 4;
                        return;
                    }
                    if (Inv.freeSlots(p) == 0) {
                        int fora = naoCabem(p);
                        ok("inventory full after mining " + mined + " " + what + (fora > 0 ? ", " + fora + " items stayed on the ground because they do not fit" : "")
                                + "." + gained(p));
                        return;
                    }
                    List<BlockPos> cand = findBlocks(p, filter, radius, so != null ? 4000 : solta != null || b.tasks.insiste().evitaAlgo() ? 400 : emGrupo() ? 64 : 24, skip);
                    // Where it died twice already: others, away from there.
                    if (b.tasks.insiste().evitaAlgo()) {
                        List<BlockPos> longe = cand.stream().filter(c -> !b.tasks.insiste().evita(c.getX(), c.getY(), c.getZ())).toList();
                        if (!longe.isEmpty()) cand.retainAll(new HashSet<>(longe)); // none elsewhere: these, it is what there is
                    }
                    // A step of a plan has other places, or other ways: never back to where it has just died.
                    if (b.tasks.passoDePlano(taskId)) cand.removeIf(c -> b.viver.barrado(p, c) != null);
                    // Its own bridges/towers/pillars are not material to collect: only the takedown at the end.
                    cand.removeIf(c -> colocados.contains(c.asLong()));
                    if (so != null) cand.removeIf(c -> !so.test(c));
                    if (taskId == 0) cand.removeIf(c -> b.viver.perigoso(this, c));
                    if (solta != null) cand.removeIf(c -> !solta.test(c));
                    long agoraT = ticks;
                    cand.removeIf(c -> adiados.getOrDefault(c.asLong(), Long.MIN_VALUE) > agoraT);
                    if (treesOnly && !cand.isEmpty()) {
                        // Wood comes from trees, never from a cabin, a fence post or the bot's own house.
                        int before = cand.size();
                        Set<Long> troncos = b.tasks.troncosDe(taskId);
                        cand.removeIf(c -> {
                            // Tree or construction: registry first, then the trunk-to-crown heuristic; in doubt, not cut.
                            if (Arvores.cortar(lvl, c, colocados, troncos)) return false;
                            skip.add(c.asLong());
                            return true;
                        });
                        if (cand.isEmpty() && before > 0) return;
                    }
                    if (!force && so == null && !cand.isEmpty()) {
                        // Digging a block that touches lava lets the lava flow in, onto the bot that walks there for the drop.
                        World lw = new World(lvl);
                        int before = cand.size();
                        cand.removeIf(c -> {
                            if (!lw.touchesLava(c.getX(), c.getY(), c.getZ())) return false;
                            skip.add(c.asLong());
                            lavaSkipped++;
                            return true;
                        });
                        if (cand.isEmpty() && before > 0) return;
                    }
                    // Up here only for what is right next to it; anything else is easier from the ground.
                    if (noAlto) cand.removeIf(c -> Body.eyeDist(p, c) > 8);
                    if (cand.isEmpty() && noAlto) {
                        noAlto = false;
                        rodadasNoAlto = 3;
                        want = mined;
                        phase = 4;
                        return;
                    }
                    if (cand.isEmpty() && !chao.isEmpty()) {
                        recolher(b, p, "fim", chao);
                        return;
                    }
                    if (cand.isEmpty()) {
                        if (mined == 0 && lavaSkipped > 0 && porque == null) {
                            fail("every " + what + " in reach touches lava (" + lavaSkipped + " blocks), digging them would let the lava in. "
                                    + "Pour water on the lava first, or block it, or pass force true if you are sure");
                            return;
                        }
                        if (mined > 0) {
                            encerrar(null, porque == null ? ", no more within " + radius + " blocks" : ", could not get the rest (" + porque + ")");
                            return;
                        }
                        String nada = porque != null ? "there is " + what + " within " + radius + " blocks of " + here(p) + " but I could not get any: " + porque
                                + (lavaSkipped > 0 ? "; " + lavaSkipped + " more touch lava" : "")
                                + ". Clear the way to it or what is on top of it, explore with looking_for " + what + " to find another" + (radius < 96 ? ", or mine again with radius 96" : "")
                                : "no " + what + " found within " + radius + " blocks of " + here(p) + " (only loaded chunks are searched)."
                                + " Next, explore with looking_for " + what + " to search farther" + (radius < 96 ? ", or mine again with radius 96" : "")
                                + ". Ores are underground, dig down or look in caves";
                        if (falhaNoFim == null && dePe(lvl)) encerrar(nada, "");
                        else fail(nada);
                        return;
                    }
                    World w = new World(lvl);
                    if (so == null && !noAlto && cand.stream().noneMatch(c -> lvl.getBlockState(c).is(net.minecraft.tags.BlockTags.LOGS))) {
                        BlockPos chaoDele = p.blockPosition().below();
                        if (!force) preferir(cand, c -> Inv.canHarvest(p, lvl.getBlockState(c)));
                        preferir(cand, c -> !c.equals(chaoDele));
                        if (!force) preferir(cand, c -> !c.equals(chaoDele) && wet(w, c) == 0);
                    }
                    BlockPos best = null;
                    double bestScore = Double.MAX_VALUE;
                    java.util.Map<BlockPos, Double> nota = new java.util.HashMap<>();
                    BlockPos sobPes = p.blockPosition().below();
                    // On the edge of a deep fall the drop may jump out and be lost: the ones farther in first, when near.
                    Set<BlockPos> beiras = new HashSet<>();
                    if (!force && so == null && !noAlto) for (BlockPos c : cand)
                        if (!lvl.getBlockState(c).is(net.minecraft.tags.BlockTags.LOGS) && GrupoMina.beira(terreno(w), c.getX(), c.getY(), c.getZ())) beiras.add(c);
                    for (BlockPos c : cand) {
                        double s = Math.sqrt(c.distSqr(p.blockPosition())) + Math.abs(c.getY() - p.getY()) * 0.7
                                + (w.exposed(c.getX(), c.getY(), c.getZ()) ? 0 : 4) + (force ? 0 : wet(w, c) * 12)
                                // The block it stands on only when it is the only one left; then it steps off first.
                                + (c.equals(sobPes) ? 1000 : 0) + (beiras.contains(c) ? 12 : 0);
                        nota.put(c, s);
                        if (s < bestScore) {
                            bestScore = s;
                            best = c;
                        }
                    }
                    target = best;
                    BlockState st = lvl.getBlockState(target);
                    if (!force && !Inv.canHarvest(p, st)) {
                        if (!chao.isEmpty()) {
                            recolher(b, p, "fim", chao); // what it already broke comes along, then it fails here
                            return;
                        }
                        fail("I need a better tool to get drops from " + Inv.id(st.getBlock()) + " (craft the right pickaxe or axe first, or pass force true)");
                        return;
                    }
                    // Exact spots (obsidian by lava) go one by one, and so do logs when forced and the last ones it gets
                    // from up its tower.
                    grupo = so == null && !noAlto && (emGrupo() || !st.is(net.minecraft.tags.BlockTags.LOGS));
                    if (grupo) {
                        lado = null;
                        // The search takes the cheapest to get to: an edge is not even offered when one farther in scored better.
                        if (!beiras.contains(target)) cand.removeIf(beiras::contains);
                        alvos = juntar(p, w, cand, nota);
                        double[] parada = GrupoMina.parada(new double[]{p.getX(), p.getY(), p.getZ()},
                                new double[]{target.getX() + 0.5, emGrupo() ? p.getY() : target.getY(), target.getZ() + 0.5}, 4.2); // a trunk is cut from its foot
                        String ja = motivoJa(p, chao, parada);
                        if (ja != null) {
                            recolher(b, p, ja, chao);
                            return;
                        }
                        b.nav.go(meta(w, alvos), true);
                        centrando = 0;
                    } else b.nav.go(PathSearch.reach(w, target, 4.2), true);
                    b.nav.destinoFixo();
                    phase = 1;
                }
                case 1 -> {
                    if (grupo) {
                        andarGrupo(b, p, lvl);
                        return;
                    }
                    if (!filter.test(lvl.getBlockState(target)) || so != null && !so.test(target)) {
                        phase = 0;
                        return;
                    }
                    Nav.St st = b.nav.tick(p);
                    if (st == Nav.St.ARRIVED || st == Nav.St.IDLE && PathSearch.alcanca(p, target, 4.5)) {
                        b.nav.stop(p);
                        digger = new Body.Digger(target).coletar();
                        phase = 2;
                    } else if (st == Nav.St.IDLE) {
                        // A reflex (eating, breathing, a fight) stopped the walk: walk again, the target is still fine.
                        b.nav.go(PathSearch.reach(new World(lvl), target, 4.2), true);
                    } else if (st == Nav.St.FAILED) {
                        if (fromTree && startClimb(b, p)) return;
                        if (fromTree && Body.eyeDist(p, target) <= 4.3) {
                            // Hidden by another log and no other way to it: better this than leaving half a tree.
                            digger = new Body.Digger(target).coletar();
                            phase = 2;
                            return;
                        }
                        // Only "no path" is unreachable; "too far or blocked" (the search ran out of nodes) is
                        // tried again later, up to 3 times, before giving up on that block.
                        String erro = b.nav.error == null ? "" : b.nav.error;
                        int vezes = esgotados.merge(target.asLong(), 1, Integer::sum);
                        if (erro.startsWith("too far") && vezes <= 3) {
                            adiados.put(target.asLong(), (long) ticks + 200);
                            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("BUSCA_ESGOTADA tarefa={} alvo={} vez={} tenta depois", taskId, fmt(target), vezes);
                            phase = 0;
                            return;
                        }
                        skip.add(target.asLong());
                        maisUmaFalha(b, p);
                    }
                }
                case 5 -> climb(b, p);
                case 6 -> descend(b, p);
                case 2 -> {
                    StringBuilder why = new StringBuilder();
                    boolean wasLog = lvl.getBlockState(target).is(net.minecraft.tags.BlockTags.LOGS);
                    if (grupo && (!filter.test(lvl.getBlockState(target)) && !(fromTree && wasLog)
                            || !force && new World(lvl).touchesLava(target.getX(), target.getY(), target.getZ()))) {
                        // Gone, or the last break let lava reach it: choose again, the checks there leave it out.
                        digger.cancel(p);
                        phase = 0;
                        return;
                    }
                    int r = digger.tick(p, why);
                    if (r == 0) return;
                    if (r < 0 && grupo && why.toString().equals("block out of reach")) {
                        devolver();
                        phase = 0; // a fight or a push moved it: the block is still good
                        return;
                    }
                    if (r < 0) {
                        skip.add(target.asLong());
                        if (grupo) porque = why.toString();
                        phase = 0;
                        if (++failures > 10) {
                            String fim = why + ", mined " + mined + ".";
                            if (soltos.isEmpty()) fail(fim + gained(p));
                            else encerrar(fim, "");
                        }
                        return;
                    }
                    mined++;
                    lastBroken = target;
                    broken.add(target);
                    collectTicks = 0;
                    chasing = null;
                    if (fromTree) treeLogs++;
                    if (wasLog) queueTree(lvl, target);
                    if (grupo) {
                        depoisDeQuebrar(b, p, lvl);
                        return;
                    }
                    recolhendo = false;
                    // Up on a pillar the drops fall down; the last sweep picks them up.
                    phase = pillar.isEmpty() ? 3 : 0;
                }
                case 9 -> {
                    Nav.St ate = b.nav.tick(p);
                    if (ate == Nav.St.WORKING) return;
                    if (ate == Nav.St.IDLE) {
                        irATerra(b); // a reflex stopped it: go on
                        return;
                    }
                    b.nav.stop(p);
                    if (ate == Nav.St.FAILED) terra.clear();
                    digger = null;
                    phase = 10;
                }
                case 10 -> cavarTerra(b, p, lvl);
                case 11 -> quebrarFolha(p);
                case 8 -> {
                    // Back to the drops it left behind when it was cut off (pause, death, "pare").
                    Nav.St volta = b.nav.tick(p);
                    if (volta == Nav.St.WORKING) return;
                    if (volta == Nav.St.IDLE && chaoEm != null) {
                        b.nav.go(PathSearch.near(chaoEm.x, chaoEm.y, chaoEm.z, 4), true); // a reflex stopped it: go on
                        return;
                    }
                    b.nav.stop(p);
                    chaoEm = null;
                    esperaChao = ticks + 40;
                    phase = 0;
                }
                case 3 -> {
                    if (recolhendo) {
                        recolherGrupo(b, p, lvl);
                        return;
                    }
                    if (++collectTicks > 100) {
                        phase = 0;
                        return;
                    }
                    Vec3 at = Vec3.atCenterOf(lastBroken);
                    List<ItemEntity> items = lvl.getEntitiesOfClass(ItemEntity.class, new AABB(lastBroken).inflate(6),
                            e -> e.isAlive() && e.position().distanceTo(at) < 7 && !largado(p, e));
                    if (items.isEmpty() || Inv.freeSlots(p) == 0) {
                        phase = 0;
                        return;
                    }
                    ItemEntity it = items.get(0);
                    for (ItemEntity e : items) if (e.distanceTo(p) < it.distanceTo(p)) it = e;
                    if (caindo(it)) return;
                    if (!it.getUUID().equals(chasing) || b.nav.state() != Nav.St.WORKING) {
                        b.nav.pegar(p, it, true);
                        chasing = it.getUUID();
                    }
                    if (b.nav.tick(p) == Nav.St.FAILED) {
                        if (esperarCair(it)) return;
                        // Out of reach without spending a task's material: the drop is not worth it (net <= 0). The
                        // backpack check at the end mines one more instead.
                        com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("COLETA_DESISTE tarefa={} item em {} motivo=so com material protegido ou sem caminho",
                                taskId, Actions.fmt(it.blockPosition()));
                        desistidos.add(it.getUUID());
                        phase = 0;
                    }
                }
                case 4 -> {
                    // Last sweep for drops that fell or bounced away while the bot moved on.
                    ItemEntity it = null;
                    // What was out of reach (falling, or from up a tower) may lie on the ground by now: try all once more.
                    if (sweepTicks == 0) desistidos.clear();
                    if (b.nav.state() != Nav.St.WORKING && soltarDaFolha(b, p, lvl)) return;
                    // More blocks broken in a group, more to look for; exact spots as before.
                    int limite = 200 + (so == null ? 10 * Math.min(broken.size(), 60) : 0);
                    // Up a tower that changed column: nothing below is worth jumping down for, the other column would stay up.
                    double soAcima = !varreuDepois && outraColuna(p, lvl) ? p.getY() - 1.5 : -Double.MAX_VALUE;
                    boolean noAr = false;
                    if (++sweepTicks < limite && Inv.freeSlots(p) > 0) {
                        for (BlockPos bp : broken) {
                            Vec3 at = Vec3.atCenterOf(bp);
                            // Drops of high logs land at the foot of the tree, so measure sideways.
                            for (ItemEntity e : lvl.getEntitiesOfClass(ItemEntity.class, new AABB(bp).inflate(8, 16, 8),
                                    e -> e.isAlive() && Math.hypot(e.getX() - at.x, e.getZ() - at.z) < 9 && Math.abs(e.getY() - at.y) < 16 && !largado(p, e))) {
                                if (e.getY() < soAcima) {
                                    noAr |= voando(e);
                                    continue;
                                }
                                if (it == null || e.distanceTo(p) < it.distanceTo(p)) it = e;
                            }
                        }
                    }
                    if (it == null && (noAr || caindoDaFolha(p, lvl))) return; // where it lands decides what is missing
                    if (it == null) {
                        // Blocks it pillared or bridged with on the way to high logs come down again where it can reach them.
                        // Everything this task put down comes down again (task material too, not only junk).
                        if (completaNoAlto(b, p, lvl)) return;
                        // What did not come down between two trees gets its try at the end, as always.
                        desmontados.removeAll(naoDesmontou);
                        naoDesmontou.clear();
                        scaffold.clear();
                        for (long l : creditoDe) {
                            BlockPos q = BlockPos.of(l);
                            if (!lvl.getBlockState(q).isAir() && !desmontados.contains(l)) scaffold.add(q);
                        }
                        desmontados.addAll(creditoDe);
                        b.nav.pillared.clear();
                        if (!scaffold.isEmpty()) {
                            scaffold.sort((a, c) -> Integer.compare(c.getY(), a.getY()));
                            phase = 7;
                            return;
                        }
                        if (torreDeNovo(lvl)) {
                            phase = 7;
                            return;
                        }
                        if (falhaNoFim != null) {
                            fail(falhaNoFim);
                            return;
                        }
                        if (faltaDeNovo() || faltaNaMochila(p)) return;
                        ok("mined " + mined + " " + what + (treeLogs > 0 ? " (" + treeLogs + " of them to finish cutting the trees down)" : "")
                                + tail + sobrouDaTorre(lvl, "") + ", now at " + here(p) + "." + gained(p));
                        return;
                    }
                    if (caindo(it)) return;
                    if (!it.getUUID().equals(chasing) || b.nav.state() != Nav.St.WORKING) {
                        b.nav.pegar(p, it, true);
                        chasing = it.getUUID();
                    }
                    if (b.nav.tick(p) == Nav.St.FAILED) {
                        if (esperarCair(it)) return;
                        com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("COLETA_DESISTE tarefa={} item em {} motivo=so com material protegido ou sem caminho",
                                taskId, Actions.fmt(it.blockPosition()));
                        desistidos.add(it.getUUID());
                        chasing = null;
                        sweepTicks += 40;
                    }
                }
                case 7 -> {
                    if (unpile == null) {
                        if (scaffold.isEmpty()) {
                            if (desceAgora) {
                                desceAgora = false; // back on the ground: pick up what fell and go on
                                desistidos.clear(); // what was out of reach from up there may not be from here
                                phase = 0;
                                return;
                            }
                            if (torreDeNovo(lvl)) return;
                            if (!varreuDepois) {
                                // The blocks it took down dropped as items: pick those up before finishing.
                                varreuDepois = true;
                                sweepTicks = 0;
                                phase = 4;
                                return;
                            }
                            if (falhaNoFim != null) {
                                fail(falhaNoFim);
                                return;
                            }
                            if (faltaDeNovo() || faltaNaMochila(p)) return;
                            ok("mined " + mined + " " + what + (treeLogs > 0 ? " (" + treeLogs + " of them to finish cutting the trees down)" : "")
                                    + tail + sobrouDaTorre(lvl, ", took down the blocks it climbed on") + ", now at " + here(p) + "." + gained(p));
                            return;
                        }
                        if (soltarDaFolha(b, p, lvl)) return; // on the way down more of them come within reach
                        desmonta = scaffold.remove(0);
                        if (!creditoDe.contains(desmonta.asLong())) return; // gone, or somebody else's block by now
                        unpile = new BreakAt(desmonta);
                        if (!treesOnly || voltasTorre % 2 == 0) unpile.noBuild();
                    }
                    if (!creditoDe.contains(desmonta.asLong())) {
                        unpile.cleanup(b, p);
                        unpile = null;
                        return;
                    }
                    unpile.ticks++;
                    unpile.tick(b, p);
                    if (!unpile.done()) return;
                    unpile.cleanup(b, p);
                    if (unpile.failed) com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("DESMONTA_FALHOU tarefa={} em {} motivo=\"{}\"", taskId, fmt(desmonta), unpile.result());
                    if (unpile.failed && desceAgora) naoDesmontou.add(desmonta.asLong());
                    if (!unpile.failed) {
                        broken.add(desmonta); // the sweep looks for its drop too
                        if (desceAgora) soltos.add(desmonta);
                        desmontados.remove(desmonta.asLong()); // put there again, it comes down again
                    }
                    unpile = null;
                }
                default -> phase = 0;
            }
        }

        // ---- Trees in groups: everything in reach and in sight first, the drops of all of it together.

        /** Its own blocks that stand, highest first. */
        private List<BlockPos> dePeAinda(ServerLevel lvl) {
            List<BlockPos> r = new ArrayList<>();
            for (long l : creditoDe) if (!lvl.getBlockState(BlockPos.of(l)).canBeReplaced()) r.add(BlockPos.of(l));
            r.sort((a, c) -> Integer.compare(c.getY(), a.getY()));
            return r;
        }

        /** It stands on its tower, or just beside the top, and some of what it put here is not in the column under its feet. */
        private boolean outraColuna(ServerPlayer p, ServerLevel lvl) {
            if (!treesOnly || so != null || voltasTorre >= VOLTAS_TORRE || torrePerto(p, lvl) == 0) return false;
            BlockPos c = p.blockPosition();
            return dePeAinda(lvl).stream().anyMatch(q -> (q.getX() != c.getX() || q.getZ() != c.getZ())
                    && Math.hypot(q.getX() + 0.5 - p.getX(), q.getZ() + 0.5 - p.getZ()) <= 8);
        }

        /** Rounds of taking down what the first one left: odd ones may climb on new blocks, the even one after it takes those down. Only up a tree: a bridge over lava gets one more look, nothing new. */
        private int voltasTorre;
        private static final int VOLTAS_TORRE = 4;

        /** What it put down always comes down again: looks at the blocks themselves, not at its list. True when it goes on. */
        private boolean torreDeNovo(ServerLevel lvl) {
            List<BlockPos> resta = dePeAinda(lvl);
            if (resta.isEmpty() || voltasTorre >= (treesOnly ? VOLTAS_TORRE : 1)) {
                if (treesOnly && voltasTorre % 2 != 0) voltasTorre++;
                return false;
            }
            voltasTorre++;
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("TORRE_DE_NOVO tarefa={} de_pe={} mais_alto={} vez={}", taskId, resta.size(), fmt(resta.get(0)), voltasTorre);
            scaffold.addAll(resta);
            for (BlockPos q : resta) desmontados.add(q.asLong());
            return true;
        }

        private String sobrouDaTorre(ServerLevel lvl, String nada) {
            List<BlockPos> resta = dePeAinda(lvl);
            return resta.isEmpty() ? nada : ", but could not take down " + resta.size() + " of the blocks it climbed on, the highest at " + fmt(resta.get(0));
        }

        /** Taking its tower down between two trees, not at the end. */
        private boolean desceAgora;
        private boolean desceuPorMaterial;
        /** Its own blocks that failed to come down on the way: tried again at the end, not before (or it would go round and round). */
        private final Set<Long> naoDesmontou = new HashSet<>();
        /** While picking up from up its tower: nothing below this height, that waits for the way down. */
        private double piso = -Double.MAX_VALUE;

        private boolean emGrupo() {
            return treesOnly && so == null && !noAlto;
        }

        /** It is what was asked for, or a log of a tree it is cutting (a tree is always cut down whole). */
        private boolean serve(BlockState s, BlockPos c) {
            return filter.test(s) && (solta == null || solta.test(c)) || s.is(net.minecraft.tags.BlockTags.LOGS) && tree.contains(c);
        }

        /** How many blocks this task put down it stands on, one on the other; 0 on anything else. */
        private int torreDele(ServerPlayer p, ServerLevel lvl) {
            BlockPos c = p.blockPosition();
            if (!creditoDe.contains(c.below().asLong())) c = c.below(); // in the middle of a jump
            int n = 0;
            for (c = c.below(); creditoDe.contains(c.asLong()) && !lvl.getBlockState(c).isAir(); c = c.below()) n++;
            return n;
        }

        private static final double PERTO_DA_TORRE = 6;

        /** The same, also when it just stepped off its tower onto the leaves around: from there too, down is a long way. */
        private int torrePerto(ServerPlayer p, ServerLevel lvl) {
            int n = torreDele(p, lvl), baixo = Integer.MAX_VALUE, alto = Integer.MIN_VALUE;
            if (n > 0) return n;
            // Only on the tree itself: on a slope next to an old bridge of its own it is on the ground.
            BlockState chao = lvl.getBlockState(BlockPos.containing(p.getX(), p.getY() - 0.2, p.getZ()));
            if (!chao.is(net.minecraft.tags.BlockTags.LEAVES) && !chao.is(net.minecraft.tags.BlockTags.LOGS)) return 0;
            for (long l : creditoDe) {
                BlockPos q = BlockPos.of(l);
                if (Math.hypot(q.getX() + 0.5 - p.getX(), q.getZ() + 0.5 - p.getZ()) > PERTO_DA_TORRE || lvl.getBlockState(q).isAir()) continue;
                baixo = Math.min(baixo, q.getY());
                alto = Math.max(alto, q.getY());
            }
            return alto >= baixo && p.getY() >= baixo + 2 && alto <= p.getY() + 1 && alto >= p.getY() - 4 ? alto - baixo + 1 : 0;
        }

        /** Logs of this same tree, from its feet up, that are not on the list. */
        private List<BlockPos> acimaDaqui(ServerPlayer p, ServerLevel lvl) {
            List<BlockPos> l = findBlocks(p, s -> filter.test(s) && s.is(net.minecraft.tags.BlockTags.LOGS), 32, 96, skip);
            l.removeIf(c -> c.getY() < p.getY() - 0.5 || Math.hypot(c.getX() + 0.5 - p.getX(), c.getZ() + 0.5 - p.getZ()) > 5 || creditoDe.contains(c.asLong())
                    || adiados.getOrDefault(c.asLong(), Long.MIN_VALUE) > ticks || !Arvores.cortar(lvl, c, creditoDe, troncosDaTarefa));
            l.sort(java.util.Comparator.comparingInt(BlockPos::getY));
            // Only what hangs together with the last one it cut, a gap of one at most: the tree next to it is cut from its own foot.
            World w = new World(lvl);
            List<BlockPos> desta = new ArrayList<>();
            for (BlockPos c : l) {
                boolean liga = lastBroken != null && c.distChessboard(lastBroken) <= 2;
                for (BlockPos d : desta) liga |= c.distChessboard(d) <= 2;
                if (liga && !w.touchesLava(c.getX(), c.getY(), c.getZ())) desta.add(c);
            }
            return desta;
        }

        /** Blocks still to go up for the last log it needs of this tree. */
        private int faltaSubir(ServerPlayer p) {
            int cortar = Math.min(tree.size(), want - mined);
            return TorreTerra.altura(tree.stream().skip(Math.max(0, cortar - 1)).findFirst().orElse(target).getY(), (int) Math.floor(p.getY() + 0.05));
        }

        /** The next log of the tree it is cutting: from here, then the nearest by the real way. */
        private void proximaTora(Bot b, ServerPlayer p, ServerLevel lvl, World w) {
            fromTree = true;
            grupo = true;
            BlockPos aqui = alvoDaqui(p, lvl, w);
            // Only leaves in between: they are cleared first (Digger).
            if (aqui == null) aqui = PathSearch.alcancado(w, tree.stream().filter(c -> podeCavar(p, w, c)).toList(), 4.2, Nav.feet(w, p));
            if (aqui == null && !pillar.isEmpty()) {
                // Hidden by another log: better this than coming down only to climb again.
                for (BlockPos c : tree) if (aqui == null && Body.eyeDist(p, c) <= 4.3) aqui = c;
                if (aqui == null) {
                    phase = 6; // out of reach from up here: come down first, never leave a pillar standing
                    return;
                }
            }
            if (aqui != null) {
                cavar(b, p, aqui);
                return;
            }
            target = tree.peekFirst();
            int torre = torrePerto(p, lvl), subir = faltaSubir(p), material = Inv.count(p, Inv.colocavel(p));
            if (torre > 0) {
                if (soltarDaFolha(b, p, lvl) || recolherNoAlto(b, p, torre, material - subir)) return;
                boolean sumindo = sumindo(p, lvl, torre);
                if (ArvoreAlta.decidir(new ArvoreAlta.Vista(torre, false, tree.size(), true, sumindo ? 1 : 0, material, subir, sumindo, false, desceuPorMaterial)) == ArvoreAlta.Passo.DESCER
                        && desmontarAqui(b, p, lvl)) return;
            } else {
                if (esperarOuVoltarAoChao(b, p)) return; // after a pause or a death
                List<ItemEntity> chao = noChao(p);
                boolean alta = target.getY() + 0.5 - p.getEyeY() > 4;
                if (!chao.isEmpty()) {
                    // All that is left is too high for the ground: what fell comes along first, it may be what it climbs on.
                    boolean antes = ArvoreAlta.decidir(new ArvoreAlta.Vista(0, false, tree.size(), alta, chao.size(), material, subir, false, false, false)) == ArvoreAlta.Passo.RECOLHER;
                    String ja = antes ? "subir" : motivoJa(p, chao, GrupoMina.parada(new double[]{p.getX(), p.getY(), p.getZ()},
                            new double[]{target.getX() + 0.5, p.getY(), target.getZ() + 0.5}, 4.2));
                    if (ja != null) {
                        recolher(b, p, ja, chao);
                        return;
                    }
                }
                if (alta && !terraDecidida && buscarTerra(b, p, lvl, w)) return;
            }
            if (umPorVez > 0) {
                umPorVez--;
                alvos = List.of(target);
            } else alvos = tree.stream().limit(GrupoMina.CANDIDATOS).toList();
            b.nav.go(meta(w, alvos), true);
            b.nav.destinoFixo();
            centrando = 0;
            phase = 1;
        }

        /** The dirt to dig for the tower, and where it stands to do it; asked once for each tree. */
        private final java.util.ArrayDeque<BlockPos> terra = new java.util.ArrayDeque<>();
        private BlockPos terraDe;
        private boolean terraDecidida;
        /** The kinds of ground it may take for that now. */
        private final Set<net.minecraft.world.level.block.Block> terraServe = new HashSet<>();

        /**
         * Before the climb: dirt from the ground beside the tree, when that takes less time in all than climbing on the logs
         * and breaking them again. False when it goes on as before.
         */
        private boolean buscarTerra(Bot b, ServerPlayer p, ServerLevel lvl, World w) {
            terraDecidida = true;
            BlockPos pes = Nav.feet(w, p);
            int cortar = Math.min(tree.size(), want - mined);
            int topo = tree.stream().skip(Math.max(0, cortar - 1)).findFirst().orElse(target).getY();
            int altura = TorreTerra.altura(topo, pes.getY()), tem = Inv.count(p, Inv.entulhoLivre(p)), n = altura - tem;
            if (altura == 0) return false;
            if (n <= 0) {
                com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("DECISAO_TORRE tarefa={} blocos={} entulho_na_mochila={} escolha=mochila", taskId, altura, tem);
                return false;
            }
            // Free rubble only: with a task that needs dirt around, what it dug would be that task's.
            if (!Config.botDigForPaths || Inv.freeSlots(p) <= GrupoMina.ESPACOS) return false;
            Predicate<ItemStack> livre = Inv.entulhoLivre(p), reservado = Inv.protegido(p);
            terraServe.clear();
            for (var t : List.of(Blocks.DIRT, Blocks.GRASS_BLOCK, Blocks.PODZOL, Blocks.COARSE_DIRT, Blocks.MYCELIUM)) {
                // Neither the block nor what it drops may be wanted by a task, and what it drops must be good to climb on.
                String cai = RequisitosJogo.dropDe(p, t.defaultBlockState());
                if (cai != null && !reservado.test(new ItemStack(t)) && livre.test(new ItemStack(BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(cai))))) terraServe.add(t);
            }
            if (terraServe.isEmpty()) return false;
            BlockState chaoDeTerra = Blocks.DIRT.defaultBlockState(), tora = lvl.getBlockState(target);
            int quebraTerra = Inv.breakTicks(p, chaoDeTerra, chaoDeTerra.getDestroySpeed(lvl, pes)), quebraTora = Inv.breakTicks(p, tora, tora.getDestroySpeed(lvl, target));
            TorreTerra.Conta melhor = null;
            int ganho = Integer.MIN_VALUE;
            for (Direction d : Direction.Plane.HORIZONTAL) for (int longe = 5; longe <= 9; longe++) {
                BlockPos s = null;
                for (int dy = 1; dy >= -2 && s == null; dy--) {
                    BlockPos c = new BlockPos(target.getX() + d.getStepX() * longe, pes.getY() + dy, target.getZ() + d.getStepZ() * longe);
                    if (w.standable(c.getX(), c.getY(), c.getZ()) && w.floor(c.getX(), c.getY() - 1, c.getZ())) s = c;
                }
                if (s == null) continue;
                List<BlockPos> l = canteiro(lvl, w, s, d, n);
                if (l.isEmpty()) continue;
                var conta = TorreTerra.conta(l.size(), Math.sqrt(s.distSqr(pes)), longe, quebraTerra, quebraTora);
                if (conta.toras() - conta.terra() <= ganho || obraPerto(lvl, w, l)) continue;
                ganho = conta.toras() - conta.terra();
                melhor = conta;
                terra.clear();
                terra.addAll(l);
                terraDe = s;
            }
            if (melhor == null) {
                com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("DECISAO_TORRE tarefa={} blocos={} entulho_na_mochila={} escolha=toras motivo=sem terra que se possa tirar por perto", taskId, altura, tem);
                return false;
            }
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("DECISAO_TORRE tarefa={} blocos={} entulho_na_mochila={} buscar={} terra={}t toras={}t escolha={}", taskId, altura, tem,
                    terra.size(), melhor.terra(), melhor.toras(), melhor.valeTerra() ? "terra" : "toras");
            if (!melhor.valeTerra()) {
                terra.clear();
                return false;
            }
            irATerra(b);
            return true;
        }

        private void irATerra(Bot b) {
            // Walking only: no digging and no blocks spent to fetch dirt.
            b.nav.go(PathSearch.near(terraDe.getX() + 0.5, terraDe.getY(), terraDe.getZ() + 0.5, 0.4), false);
            phase = 9;
        }

        /**
         * Up to n blocks of the ground beyond s, on the side away from the tree: it never walks over the holes to come back,
         * and the logs do not fall there. One layer only, with ground under it.
         */
        private List<BlockPos> canteiro(ServerLevel lvl, World w, BlockPos s, Direction d, int n) {
            List<BlockPos> out = new ArrayList<>();
            Direction lado = d.getClockWise();
            for (int f = 1; f <= 3; f++) for (int l : new int[]{0, -1, 1, -2, 2}) {
                BlockPos c = s.below().relative(d, f).relative(lado, l);
                if (out.size() < n && terraBoa(lvl, w, c)) out.add(c);
            }
            return out;
        }

        private boolean terraBoa(ServerLevel lvl, World w, BlockPos c) {
            BlockState s = w.state(c), cima = w.state(c.above());
            if (s == null || cima == null || !terraServe.contains(s.getBlock())) return false;
            if (!cima.canBeReplaced() || !cima.getFluidState().isEmpty() || !w.floor(c.getX(), c.getY() - 1, c.getZ())) return false;
            if (skip.contains(c.asLong()) || creditoDe.contains(c.asLong()) || Construcoes26.registrado(lvl, c) || w.touchesLava(c.getX(), c.getY(), c.getZ()) || wet(w, c) > 0) return false;
            for (BlockPos t : tree) if (Math.max(Math.abs(t.getX() - c.getX()), Math.abs(t.getZ() - c.getZ())) < 4) return false;
            for (BlockPos t : soltos) if (Math.max(Math.abs(t.getX() - c.getX()), Math.abs(t.getZ() - c.getZ())) < 4 && !terraTirada.contains(t)) return false;
            return true;
        }

        /** Dirt already dug: its neighbours are still good. */
        private final Set<BlockPos> terraTirada = new HashSet<>();

        /** Something built, or put there by a player, within 3 blocks of the patch: hands off (in doubt, not touched). */
        private static boolean obraPerto(ServerLevel lvl, World w, List<BlockPos> l) {
            AABB box = new AABB(l.get(0));
            for (BlockPos c : l) box = box.minmax(new AABB(c));
            for (BlockPos c : BlockPos.betweenClosed((int) box.minX - 3, (int) box.minY - 2, (int) box.minZ - 3, (int) box.maxX + 2, (int) box.maxY + 3, (int) box.maxZ + 2)) {
                BlockState s = w.state(c);
                if (s == null) return true;
                if (s.isAir()) continue;
                if (Construcoes26.registrado(lvl, c) || s.getFluidState().isEmpty() && !w.natural(s) && !s.is(net.minecraft.tags.BlockTags.LOGS)
                        && !s.is(net.minecraft.tags.BlockTags.LEAVES) && !s.getCollisionShape(lvl, c).isEmpty()) return true;
            }
            return false;
        }

        private void cavarTerra(Bot b, ServerPlayer p, ServerLevel lvl) {
            if (digger == null) {
                BlockPos c = terra.pollFirst();
                if (c == null) {
                    List<ItemEntity> chao = noChao(p);
                    if (chao.isEmpty()) phase = 0;
                    else recolher(b, p, "terra", chao);
                    return;
                }
                // Checked again here: never under its feet, and only what it can hit from where it stands.
                boolean sustenta = p.getBoundingBox().move(0, -0.6, 0).intersects(new AABB(c));
                if (sustenta || !PathSearch.alcanca(p, c, 4.5) || !terraBoa(lvl, new World(lvl), c)) return;
                digger = new Body.Digger(c);
            }
            BlockPos c = digger.pos;
            int r = digger.tick(p, new StringBuilder());
            if (r == 0) return;
            digger = null;
            if (r < 0) return;
            terraTirada.add(c);
            soltos.add(c);
        }

        /** Logs at the foot of the tower about to disappear (5 minutes): down for them, when they are worth building it again. */
        private boolean sumindo(ServerPlayer p, ServerLevel lvl, int torre) {
            int itens = 0, resta = Integer.MAX_VALUE;
            for (ItemEntity e : noChao(p)) {
                if (!e.getItem().is(net.minecraft.tags.ItemTags.LOGS)) continue;
                itens += e.getItem().getCount();
                resta = Math.min(resta, e.lifespan - e.getAge());
            }
            if (itens == 0) return false;
            BlockPos baixo = p.blockPosition().below();
            BlockState bloco = lvl.getBlockState(baixo), tora = lvl.getBlockState(target);
            int quebraTorre = Inv.breakTicks(p, bloco, bloco.getDestroySpeed(lvl, baixo)), quebraTora = Inv.breakTicks(p, tora, tora.getDestroySpeed(lvl, target));
            if (!TorreTerra.desceAntes(itens, resta, torre, quebraTorre, quebraTora)) return false;
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("DESCE_ANTES_DE_SUMIR tarefa={} toras_no_chao={} restam={}t torre={}", taskId, itens, resta, torre);
            return true;
        }

        // ---- Drops lying on the leaves of the tree it cuts: the leaves under them go, the drop falls to the foot.

        /** Where it was when it started on a leaf; leaves broken so far; until when one of those drops may still be falling. */
        private int voltaPara, folhas, quedaAte;
        private static final int MAX_FOLHAS = 60;

        /** Leaves that are not to be broken, and until when that is not asked again. */
        private final java.util.Map<Long, Integer> recusadas = new java.util.HashMap<>();

        /** Logs, and what its own towers are made of. */
        private static boolean material(ItemStack s) {
            return s.is(net.minecraft.tags.ItemTags.LOGS) || s.is(net.minecraft.tags.ItemTags.PLANKS) || Inv.JUNK.test(s);
        }

        /** The leaf that holds the item up, the nearest to its middle; null when something else holds it too. */
        private static BlockPos apoio(ServerLevel lvl, ItemEntity e) {
            AABB pe = e.getBoundingBox().move(0, -0.1, 0);
            BlockPos melhor = null;
            for (BlockPos c : BlockPos.betweenClosed(BlockPos.containing(pe.minX, pe.minY, pe.minZ), BlockPos.containing(pe.maxX, pe.minY, pe.maxZ))) {
                BlockState s = lvl.getBlockState(c);
                if (s.getCollisionShape(lvl, c).isEmpty()) continue;
                var fixa = net.minecraft.world.level.block.LeavesBlock.PERSISTENT;
                if (!s.is(net.minecraft.tags.BlockTags.LEAVES) || !s.hasProperty(fixa) || s.getValue(fixa)) return null;
                if (melhor == null || c.distToCenterSqr(e.position()) < melhor.distToCenterSqr(e.position())) melhor = c.immutable();
            }
            return melhor;
        }

        /** Of the tree it is cutting, not of the next one, and nothing built is touching it. */
        private boolean folhaDela(ServerLevel lvl, BlockPos f) {
            if (!Arvores.semObra(lvl, f, creditoDe)) return false;
            double propria = Double.MAX_VALUE, alheia = Double.MAX_VALUE;
            for (BlockPos c : broken) propria = Math.min(propria, Math.sqrt(c.distSqr(f)));
            for (BlockPos c : tree) propria = Math.min(propria, Math.sqrt(c.distSqr(f)));
            if (propria > ArvoreAlta.FOLHA) return false;
            int r = (int) Math.ceil(propria);
            for (BlockPos c : BlockPos.betweenClosed(f.offset(-r, -r, -r), f.offset(r, r, r)))
                if (lvl.getBlockState(c).is(net.minecraft.tags.BlockTags.LOGS) && !creditoDe.contains(c.asLong()) && !treeSeen.contains(c.asLong())) alheia = Math.min(alheia, Math.sqrt(c.distSqr(f)));
            return ArvoreAlta.folhaDaArvore(propria, alheia);
        }

        /** A drop on leaves within reach: starts on the leaf under it, without a step. True when it did. */
        private boolean soltarDaFolha(Bot b, ServerPlayer p, ServerLevel lvl) {
            if (!treesOnly || so != null || folhas >= MAX_FOLHAS || broken.isEmpty()) return false;
            boolean torre = phase != 7 && torrePerto(p, lvl) > 0; // on its way down all of it is wanted below
            int material = Inv.count(p, Inv.colocavel(p)), subir = tree.isEmpty() ? 0 : faltaSubir(p);
            for (ItemEntity e : lvl.getEntitiesOfClass(ItemEntity.class, p.getBoundingBox().inflate(5), i -> i.isAlive() && !voando(i) && material(i.getItem()))) {
                BlockPos f = apoio(lvl, e);
                if (f == null || skip.contains(f.asLong()) || recusadas.getOrDefault(f.asLong(), 0) > ticks || !ArvoreAlta.derruba(torre, tree.size(), material, subir, desistidos.contains(e.getUUID()))) continue;
                // Never the leaf that holds itself up.
                if (p.getBoundingBox().move(0, -0.6, 0).intersects(new AABB(f)) || !PathSearch.alcanca(p, f, 4.3)) continue;
                if (!folhaDela(lvl, f)) {
                    recusadas.put(f.asLong(), ticks + 100);
                    continue;
                }
                b.nav.stop(p);
                chasing = null;
                digger = new Body.Digger(f);
                desistidos.remove(e.getUUID()); // where it lands is another story
                voltaPara = phase;
                phase = 11;
                return true;
            }
            return false;
        }

        private void quebrarFolha(ServerPlayer p) {
            if (digger != null) {
                BlockPos f = digger.pos;
                int r = digger.tick(p, new StringBuilder());
                if (r == 0) return;
                digger = null;
                folhas++;
                if (r < 0) skip.add(f.asLong());
                else {
                    quedaAte = ticks + 45;
                    com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("SOLTA_DA_FOLHA tarefa={} folha={} de={}", taskId, fmt(f), fmt(p.blockPosition()));
                }
            }
            phase = voltaPara;
        }

        /** One of the drops it let go is still in the air: where it lands decides what comes next. */
        private boolean caindoDaFolha(ServerPlayer p, ServerLevel lvl) {
            return ticks < quedaAte && !lvl.getEntitiesOfClass(ItemEntity.class, p.getBoundingBox().inflate(6, 32, 6), e -> e.isAlive() && voando(e) && material(e.getItem())).isEmpty();
        }

        /** Drops at its own height (on the leaves around the tower, or still falling past it). True when it goes for them. */
        private boolean recolherNoAlto(Bot b, ServerPlayer p, int torre, int sobra) {
            double base = p.getY() - (torre > 1 ? 1.5 : 0.5);
            List<ItemEntity> perto = noChao(p).stream().filter(e -> e.getY() >= base && e.distanceTo(p) < 7).toList();
            // Enough to climb with: what is falling past waits at the foot with the rest.
            if (perto.isEmpty() || sobra >= 0 && torre > 0 && !tree.isEmpty() && perto.stream().allMatch(Mine::voando)) return false;
            recolher(b, p, "alto", perto);
            piso = base;
            return true;
        }

        /** Takes down what it put here and stands on. False when there is nothing it can take down. */
        private boolean desmontarAqui(Bot b, ServerPlayer p, ServerLevel lvl) {
            scaffold.clear();
            for (long l : creditoDe) {
                BlockPos q = BlockPos.of(l);
                if (!desmontados.contains(l) && !lvl.getBlockState(q).isAir() && Math.hypot(q.getX() + 0.5 - p.getX(), q.getZ() + 0.5 - p.getZ()) <= 8) scaffold.add(q);
            }
            if (scaffold.isEmpty()) return false;
            scaffold.sort((a, c) -> Integer.compare(c.getY(), a.getY()));
            for (BlockPos q : scaffold) desmontados.add(q.asLong());
            b.nav.stop(p);
            b.nav.pillared.clear();
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("DESMONTA_TORRE tarefa={} blocos={} minerados={}/{}", taskId, scaffold.size(), mined, want);
            desceAgora = true;
            phase = 7;
            return true;
        }

        /** No way to any of these logs of the tree: what is on the ground to climb on, a pillar, or give them up. */
        private void falhaTora(Bot b, ServerPlayer p) {
            ServerLevel lvl = p.level();
            String erro = b.nav.error == null ? "" : b.nav.error;
            boolean semVia = erro.startsWith("no path"), esgotou = erro.startsWith("too far");
            if (semVia || esgotou) {
                List<ItemEntity> chao = noChao(p);
                int torre = torrePerto(p, lvl);
                switch (ArvoreAlta.decidir(new ArvoreAlta.Vista(torre, false, tree.size(), true, chao.size(), Inv.count(p, Inv.colocavel(p)), 0, false, true, desceuPorMaterial))) {
                    case RECOLHER -> {
                        recolher(b, p, "subir", chao);
                        return;
                    }
                    case DESCER -> {
                        desceuPorMaterial = true; // nothing left to climb on, and there is some below: once for each tree
                        if (desmontarAqui(b, p, lvl)) return;
                    }
                    default -> {}
                }
            }
            for (BlockPos c : alvos) {
                target = c;
                if (startClimb(b, p)) {
                    tree.remove(c);
                    return;
                }
            }
            for (BlockPos c : alvos) if (Body.eyeDist(p, c) <= 4.3) {
                cavar(b, p, c); // hidden by another log and no other way to it: better this than leaving half a tree
                return;
            }
            if (esgotou && alvos.size() > 1) {
                umPorVez = alvos.size();
                com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("GRUPO_UM_POR_VEZ tarefa={} alvos={} motivo={}", taskId, umPorVez, erro);
                phase = 0;
                return;
            }
            // Up a tower it is now or never: later would mean the whole tower again.
            if (esgotou && torrePerto(p, lvl) == 0 && esgotados.merge(alvos.get(0).asLong(), 1, Integer::sum) <= 3) {
                // Off the tree's list: the search for targets finds it again later.
                adiados.put(alvos.get(0).asLong(), (long) ticks + 200);
                tree.remove(alvos.get(0));
                com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("BUSCA_ESGOTADA tarefa={} alvo={} tenta depois", taskId, fmt(alvos.get(0)));
                phase = 0;
                return;
            }
            // Stuck on the way to one of them: only that one is given up.
            List<BlockPos> fora = semVia || esgotou ? alvos : List.of(alvoDaRota(b, p));
            for (BlockPos c : fora) skip.add(c.asLong());
            porque = erro;
            maisUmaFalha(b, p);
        }

        // ---- Mining in groups. Not for exact spots.

        /** This target is mined in a group; the targets the search may choose from. */
        private boolean grupo;
        private List<BlockPos> alvos = List.of();
        /** After a search among all of them ran out: that many targets are tried one by one, as before. */
        private int umPorVez;
        /** Arrived, but nothing could be hit from there: times in a row. */
        private int semAlvo;
        /** Ticks spent stepping to the middle of its cell, clear of what would fall. */
        private int centrando;
        /** Why the last target of a group was left out, for the report: "none found" would not be true. */
        private String porque;
        /** Broken blocks whose drops were not picked up yet, and where a drop of them was last seen. */
        private final List<BlockPos> soltos = new ArrayList<>();
        private Vec3 chaoEm;
        private net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> chaoDim;
        /** Until when to wait for drops to show up (their chunk was just loaded) before forgetting them. */
        private int esperaChao;
        /** Picking up a group: why, the cell it goes to, cells that did not work, and progress. */
        private boolean recolhendo;
        /** When to ask (again) whether the iron it has, with what is on the ground, is worth a pickaxe now. */
        private int perguntaFerro;
        private String motivoRecolha = "";
        private GrupoMina.Cel posicao;
        private final Set<GrupoMina.Cel> posTentadas = new HashSet<>();
        private int posFalhas, esperaNaPos, itensAntes;
        private double menorDist;

        /** Between two targets with nothing left behind: the queue may stop it here at no cost. */
        boolean entreAlvos() {
            return phase <= 1 && soltos.isEmpty() && pillar.isEmpty() && tree.isEmpty() && !noAlto;
        }

        /** Leaves only these when there is any: the others are a last resort. */
        private static void preferir(List<BlockPos> cand, Predicate<BlockPos> bom) {
            if (cand.stream().anyMatch(bom)) cand.removeIf(bom.negate());
        }

        /** The best targets by the usual score, the 12 first. */
        private List<BlockPos> juntar(ServerPlayer p, World w, List<BlockPos> cand, java.util.Map<BlockPos, Double> nota) {
            if (umPorVez > 0) {
                umPorVez--;
                return List.of(target);
            }
            List<BlockPos> l = new ArrayList<>(cand);
            l.removeIf(c -> !c.equals(target) && (w.state(c) == null || !emGrupo() && w.state(c).is(net.minecraft.tags.BlockTags.LOGS) || !force && !Inv.canHarvest(p, w.state(c))));
            l.sort(java.util.Comparator.comparingDouble(nota::get));
            // One log for each trunk, or the 12 would all be of the nearest tree and there would be nothing to choose.
            Set<Long> troncos = new HashSet<>();
            if (emGrupo()) l.removeIf(c -> !troncos.add(BlockPos.asLong(c.getX(), 0, c.getZ())));
            return List.copyOf(l.subList(0, Math.min(l.size(), GrupoMina.CANDIDATOS)));
        }

        /** Where to stand for any of these; under gravel or sand, never in the column where it would fall. */
        private static PathSearch.Goal meta(World w, List<BlockPos> alvos) {
            if (alvos.stream().noneMatch(c -> w.fallingAbove(c.getX(), c.getY(), c.getZ()))) return PathSearch.reachAny(w, alvos, 4.2);
            List<PathSearch.Goal> partes = new ArrayList<>(alvos.size());
            for (BlockPos c : alvos) {
                PathSearch.Goal g = PathSearch.reachAny(w, List.of(c), 4.2);
                partes.add(w.fallingAbove(c.getX(), c.getY(), c.getZ()) ? foraDaColuna(g, c) : g);
            }
            if (partes.size() == 1) return partes.get(0);
            PathSearch.Goal todos = PathSearch.reachAny(w, alvos, 4.2);
            return new PathSearch.Goal() {
                @Override public boolean reached(int x, int y, int z) {
                    for (PathSearch.Goal g : partes) if (g.reached(x, y, z)) return true;
                    return false;
                }

                @Override public double h(int x, int y, int z) {
                    return todos.h(x, y, z);
                }

                @Override public List<PathSearch.Goal> partes() {
                    return partes;
                }

                @Override public BlockPos alvo(int x, int y, int z) {
                    BlockPos perto = null;
                    for (PathSearch.Goal g : partes) {
                        if (!g.reached(x, y, z)) continue;
                        BlockPos c = g.alvo(x, y, z);
                        if (perto == null || c.distToCenterSqr(x + 0.5, y + 1.62, z + 0.5) < perto.distToCenterSqr(x + 0.5, y + 1.62, z + 0.5)) perto = c;
                    }
                    return perto != null ? perto : todos.alvo(x, y, z);
                }
            };
        }

        private static PathSearch.Goal foraDaColuna(PathSearch.Goal g, BlockPos c) {
            return new PathSearch.Goal() {
                @Override public boolean reached(int x, int y, int z) {
                    return !GrupoMina.caiNele(new GrupoMina.Cel(x, y, z), c.getX(), c.getY(), c.getZ()) && g.reached(x, y, z);
                }

                @Override public double h(int x, int y, int z) {
                    return g.h(x, y, z);
                }

                @Override public double[] target() {
                    return g.target();
                }

                @Override public boolean aberto(World w) {
                    return g.aberto(w);
                }

                @Override public BlockPos alvo(int x, int y, int z) {
                    return g.alvo(x, y, z);
                }
            };
        }

        /** In a good cell for a target under gravel, but with the body still partly in the column: step to the middle. True while it does. */
        private boolean sairDaColuna(ServerPlayer p, World w) {
            BlockPos f = Nav.feet(w, p);
            if (centrando >= 20 || alvos.stream().noneMatch(c -> w.fallingAbove(c.getX(), c.getY(), c.getZ())
                    && meta(w, List.of(c)).reached(f.getX(), f.getY(), f.getZ()))) return false;
            double cx = f.getX() + 0.5, cz = f.getZ() + 0.5;
            if (Math.hypot(cx - p.getX(), cz - p.getZ()) < 0.1) return false;
            centrando++;
            Body.face(p, cx, cz);
            p.zza = 0.3f;
            return true;
        }

        /** Where it stood when it broke blocks whose drops it could not get then, and how many times (the task's own map). */
        private java.util.Map<Long, Integer> semColeta = new java.util.HashMap<>();
        /** Where it stood when it broke each block; the spots this trip already counted against. */
        private final java.util.Map<BlockPos, Long> quebrouDe = new java.util.HashMap<>();
        private final Set<Long> contouPerda = new HashSet<>();
        /** The last look around for drops, good for the same tick and spot. */
        private GrupoMina.Alcance ultimoAlcance;
        private int alcanceEm = -1;
        private BlockPos alcancePes;
        /** The block it is walking right up to, because its drop cannot be reached from farther away; tries for each. */
        private BlockPos lado;
        private final java.util.Map<Long, Integer> idasAoLado = new java.util.HashMap<>();

        private static GrupoMina.Terreno terreno(World w) {
            return new GrupoMina.Terreno() {
                @Override public boolean aberto(int x, int y, int z) {
                    return w.passable(x, y, z);
                }

                @Override public boolean cavavel(int x, int y, int z) {
                    return Config.botDigForPaths && w.diggable(x, y, z, false);
                }

                @Override public boolean apoio(int x, int y, int z) {
                    return w.floor(x, y - 1, z) || sobe(x, y, z);
                }

                @Override public boolean perigo(int x, int y, int z) {
                    BlockState s = w.state(x, y, z);
                    return s != null && w.dangerous(s);
                }

                @Override public boolean sobe(int x, int y, int z) {
                    return w.water(x, y, z) || w.climbable(x, y, z);
                }
            };
        }

        private GrupoMina.Alcance alcance(World w, BlockPos pes) {
            if (alcanceEm != ticks || !pes.equals(alcancePes)) {
                ultimoAlcance = new GrupoMina.Alcance(terreno(w), new GrupoMina.Cel(pes.getX(), pes.getY(), pes.getZ()));
                alcanceEm = ticks;
                alcancePes = pes;
            }
            return ultimoAlcance;
        }

        /** Right beside the block, at about the height where its drop lies; not where drops were already lost twice. */
        private PathSearch.Goal aoLado(World w, BlockPos c) {
            PathSearch.Goal g = meta(w, List.of(c));
            return new PathSearch.Goal() {
                @Override public boolean reached(int x, int y, int z) {
                    return Math.abs(x - c.getX()) + Math.abs(z - c.getZ()) == 1 && Math.abs(y - c.getY()) <= 1
                            && semColeta.getOrDefault(BlockPos.asLong(x, y, z), 0) < 2 && g.reached(x, y, z);
                }

                @Override public double h(int x, int y, int z) {
                    return g.h(x, y, z);
                }

                @Override public double[] target() {
                    return g.target();
                }

                @Override public boolean aberto(World w) {
                    return g.aberto(w);
                }

                @Override public BlockPos alvo(int x, int y, int z) {
                    return c;
                }
            };
        }

        /**
         * Digs this one from here when its drop can be picked up from here without spending blocks (from a bridge
         * over the ditch, all the drops of the other side stayed there). If not, walks right up to it first, and there
         * takes the drops one at a time.
         */
        private void cavarOuChegar(Bot b, ServerPlayer p, World w, BlockPos c) {
            BlockPos pes = Nav.feet(w, p);
            int perdas = semColeta.getOrDefault(pes.asLong(), 0);
            if (force || emGrupo() || perdas == 0 && alcance(w, pes).recolhe(c.getX(), c.getY(), c.getZ())) {
                cavar(b, p, c);
                return;
            }
            boolean aoLado = aoLado(w, c).reached(pes.getX(), pes.getY(), pes.getZ());
            if (aoLado) {
                cavar(b, p, c);
                lado = c;
                return;
            }
            if (idasAoLado.merge(c.asLong(), 1, Integer::sum) <= 4) { // a fight may cut the walk short
                com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("CHEGA_AO_LADO tarefa={} alvo={} de={} motivo=o item cairia fora do alcance", taskId, fmt(c), fmt(pes));
                lado = c;
                alvos = List.of(c);
                b.nav.go(aoLado(w, c), true);
                b.nav.destinoFixo();
                centrando = 0;
                phase = 1;
                return;
            }
            b.nav.stop(p);
            skip.add(c.asLong());
            b.nav.error = porque = "what it drops would land where I cannot get it";
            maisUmaFalha(b, p);
        }

        private void cavar(Bot b, ServerPlayer p, BlockPos c) {
            b.nav.stop(p);
            target = c;
            fromTree = tree.remove(c);
            if (!fromTree) terraDecidida = false; // the first of another tree
            digger = new Body.Digger(c).coletar();
            semAlvo = 0;
            phase = 2;
        }

        private void andarGrupo(Bot b, ServerPlayer p, ServerLevel lvl) {
            alvos = alvos.stream().filter(c -> serve(lvl.getBlockState(c), c)).toList();
            if (alvos.isEmpty()) {
                phase = 0;
                return;
            }
            if (!soltos.isEmpty() && !fromTree && ticks % 10 == 0) {
                List<ItemEntity> chao = noChao(p);
                String ja = motivoJa(p, chao, new double[]{p.getX(), p.getY(), p.getZ()});
                if (ja != null) {
                    recolher(b, p, ja, chao);
                    return;
                }
            }
            Nav.St st = b.nav.tick(p);
            if (st == Nav.St.WORKING) return;
            if (st == Nav.St.FAILED) {
                falhaGrupo(b, p);
                return;
            }
            World w = new World(lvl);
            BlockPos aqui = alvoDaqui(p, lvl, w);
            if (aqui != null) {
                lado = null;
                cavar(b, p, aqui);
                return;
            }
            aqui = PathSearch.alcancado(w, alvos.stream().filter(c -> podeCavar(p, w, c)).toList(), 4.2, Nav.feet(w, p));
            if (aqui != null) {
                cavarOuChegar(b, p, w, aqui);
                return;
            }
            if (st == Nav.St.ARRIVED && sairDaColuna(p, w)) return;
            b.nav.stop(p);
            // Stopped by a reflex: walk again. Arrived with nothing to hit (it changed meanwhile): search again, 3 times.
            if (st == Nav.St.ARRIVED && ++semAlvo >= 3) {
                semAlvo = 0;
                skip.add(alvoDaRota(b, p).asLong());
                b.nav.error = "nothing to hit from there";
                porque = "I got next to it but could not hit it safely from there";
                maisUmaFalha(b, p);
                return;
            }
            phase = 0;
        }

        /** The target the walk was heading for; when the walk cannot tell, the one nearest to where it stopped. */
        private BlockPos alvoDaRota(Bot b, ServerPlayer p) {
            if (b.nav.alvo != null && alvos.contains(b.nav.alvo)) return b.nav.alvo;
            BlockPos perto = alvos.get(0);
            for (BlockPos c : alvos) if (Body.eyeDist(p, c) < Body.eyeDist(p, perto)) perto = c;
            return perto;
        }

        private void falhaGrupo(Bot b, ServerPlayer p) {
            if (fromTree) {
                falhaTora(b, p);
                return;
            }
            String erro = b.nav.error == null ? "" : b.nav.error;
            if (erro.startsWith("too far")) {
                if (alvos.size() > 1) {
                    // The search among all ran out of nodes, which says nothing about each: one at a time, as before, each with
                    // the whole budget. Putting off the 12 at once would end the task when there are no others.
                    umPorVez = alvos.size();
                    com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("GRUPO_UM_POR_VEZ tarefa={} alvos={} motivo={}", taskId, umPorVez, erro);
                    phase = 0;
                    return;
                }
                if (esgotados.merge(alvos.get(0).asLong(), 1, Integer::sum) <= 3) {
                    adiados.put(alvos.get(0).asLong(), (long) ticks + 200);
                    com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("BUSCA_ESGOTADA tarefa={} alvo={} tenta depois", taskId, fmt(alvos.get(0)));
                    phase = 0;
                    return;
                }
            } else if (!erro.startsWith("no path")) {
                // Stuck on the way to one of them: only that one is given up.
                skip.add(alvoDaRota(b, p).asLong());
                porque = erro;
                maisUmaFalha(b, p);
                return;
            }
            World w = new World(p.level());
            porque = lado != null ? "what it drops would land where I cannot get it: " + erro : (alvos.stream().allMatch(c -> w.fallingAbove(c.getX(), c.getY(), c.getZ()))
                    ? "it has gravel or sand on top, and I found no place to dig it from where that would not fall on me: " : "") + erro;
            for (BlockPos c : alvos) skip.add(c.asLong());
            maisUmaFalha(b, p);
        }

        /** One more target (or group) out of reach: go on with others, 10 times. */
        private void maisUmaFalha(Bot b, ServerPlayer p) {
            phase = 0;
            if (++failures <= 10) return;
            if (mined == 0 || !pillar.isEmpty()) {
                fail("could not reach any " + what + " (" + b.nav.error + "), mined " + mined + "." + gained(p));
            } else {
                // Keep what it got: pick up the drops and take its pillars down, then report.
                tail = ", could not reach the rest (" + b.nav.error + ")";
                tree.clear();
                phase = 4;
            }
        }

        /** Checked again before every block: lava beside it now, what holds the bot up, falling blocks over its head, the tool. */
        private boolean podeCavar(ServerPlayer p, World w, BlockPos c) {
            BlockState s = w.state(c);
            if (s == null || !serve(s, c) || skip.contains(c.asLong()) || creditoDe.contains(c.asLong())) return false;
            if (!force && (w.touchesLava(c.getX(), c.getY(), c.getZ()) || !Inv.canHarvest(p, s))) return false;
            AABB corpo = p.getBoundingBox();
            AABB bloco = new AABB(c);
            if (c.getY() < p.getY() && corpo.move(0, -0.6, 0).intersects(bloco)) return false;
            return !(w.fallingAbove(c.getX(), c.getY(), c.getZ()) && c.getY() >= p.getY() + 1 && corpo.expandTowards(0, 4, 0).intersects(bloco));
        }

        /** The nearest target (of the logs, the lowest) it can see and hit without moving; null when there is none. */
        private BlockPos alvoDaqui(ServerPlayer p, ServerLevel lvl, World w) {
            BlockPos olho = BlockPos.containing(p.getEyePosition());
            BlockPos melhor = null;
            double d = 4.3;
            BlockPos pes = Nav.feet(w, p);
            if (!force && !emGrupo() && semColeta.containsKey(pes.asLong())) return null; // drops were lost from this very spot
            GrupoMina.Alcance itens = alcance(w, pes);
            for (BlockPos m : BlockPos.betweenClosed(olho.offset(-5, -5, -5), olho.offset(5, 5, 5))) {
                BlockState s = w.state(m);
                if (s == null || s.isAir() || !serve(s, m)) continue;
                boolean tora = s.is(net.minecraft.tags.BlockTags.LOGS);
                if (tora && !emGrupo()) continue;
                // One tree at a time, or the end of the job would leave two of them half cut.
                if (tora && !tree.isEmpty() && !tree.contains(m)) continue;
                double e = Body.eyeDist(p, m);
                // Logs from the bottom up, so the drops fall all the way.
                boolean pior = e > 4.3 || melhor != null && (tora && m.getY() != melhor.getY() ? m.getY() > melhor.getY() : e > d);
                if (pior || adiados.getOrDefault(m.asLong(), Long.MIN_VALUE) > ticks) continue;
                // Under gravel or sand, or with water beside: not on the way, only when the search picks it.
                if (!podeCavar(p, w, m) || w.fallingAbove(m.getX(), m.getY(), m.getZ()) || !force && wet(w, m) > 0 || !visivel(p, lvl, m)) continue;
                // Another tree in reach, by the same rule as always: in doubt, not cut.
                if (tora && !tree.contains(m) && !Arvores.cortar(lvl, m.immutable(), creditoDe, troncosDaTarefa)) {
                    skip.add(m.asLong());
                    continue;
                }
                // A log high up drops at the foot of the tree, or on its leaves: that is for the sweep, not for here.
                if (!force && !tora && !itens.recolheCerto(m.getX(), m.getY(), m.getZ())) continue;
                melhor = m.immutable();
                d = e;
            }
            return melhor;
        }

        /** A face of the block turned to the eyes has nothing solid in between. */
        private static boolean visivel(ServerPlayer p, ServerLevel lvl, BlockPos c) {
            Vec3 olho = p.getEyePosition(), meio = Vec3.atCenterOf(c);
            for (Direction f : Direction.values()) {
                Vec3 n = new Vec3(f.getStepX(), f.getStepY(), f.getStepZ());
                if (olho.subtract(meio).dot(n) <= 0.5) continue;
                var hit = lvl.clip(new net.minecraft.world.level.ClipContext(olho, meio.add(n.scale(0.49)), net.minecraft.world.level.ClipContext.Block.COLLIDER,
                        net.minecraft.world.level.ClipContext.Fluid.NONE, p));
                if (hit.getType() == net.minecraft.world.phys.HitResult.Type.MISS || hit.getBlockPos().equals(c)) return true;
            }
            return false;
        }

        private void depoisDeQuebrar(Bot b, ServerPlayer p, ServerLevel lvl) {
            soltos.add(target);
            if (emGrupo() && torrePerto(p, lvl) > 0) {
                phase = 0; // up its tower it does not go down for the drops
                return;
            }
            if (!emGrupo()) quebrouDe.put(target, Nav.feet(new World(lvl), p).asLong());
            List<ItemEntity> chao = noChao(p);
            String ja = motivoJa(p, chao, null);
            if (ja == null && target.equals(lado) && !chao.isEmpty()) ja = "beira";
            // With drops always on the ground the queue never finds it between targets: it is asked here, and on a yes
            // everything is picked up first (nothing is left behind), which gives the queue its chance.
            if (ja == null && !emGrupo() && ticks >= perguntaFerro) {
                int ferro = chao.stream().filter(e -> e.getItem().is(Items.RAW_IRON)).mapToInt(e -> e.getItem().getCount()).sum();
                if (ferro + Inv.count(p, i -> i.is(Items.RAW_IRON) || i.is(Items.IRON_INGOT)) >= Ferramenta.FERROS) {
                    perguntaFerro = ticks + 400;
                    if (b.tasks.ferroNoChaoVale(taskId, ferro, p)) ja = "ferramenta";
                }
            }
            if (ja != null) {
                recolher(b, p, ja, chao);
                return;
            }
            BlockPos mais = mined < want && Inv.freeSlots(p) > 0 ? alvoDaqui(p, lvl, new World(lvl)) : null;
            if (mais != null) cavar(b, p, mais);
            else phase = 0;
        }

        private static boolean cabe(ServerPlayer p, ItemStack s) {
            return p.getInventory().getFreeSlot() >= 0 || p.getInventory().getSlotWithRemainingSpace(s) >= 0;
        }

        /** Drops around these blocks, near enough to be theirs. */
        private List<ItemEntity> itensPerto(ServerPlayer p, List<BlockPos> blocos) {
            if (blocos.isEmpty()) return List.of();
            AABB box = new AABB(blocos.get(0));
            for (BlockPos c : blocos) box = box.minmax(new AABB(c));
            box = box.inflate(6);
            // Drops of high logs land at the foot of the tree: measured sideways, down to the lowest log it broke.
            int pe = Integer.MAX_VALUE;
            if (treesOnly) for (BlockPos c : broken) pe = Math.min(pe, c.getY() - 2);
            if (pe < box.minY) box = box.setMinY(pe);
            int fundo = pe;
            return p.level().getEntitiesOfClass(ItemEntity.class, box, e -> {
                if (!e.isAlive()) return false;
                if (e.getY() >= fundo) for (BlockPos c : blocos) if (e.getY() < c.getY() + 7 && Math.hypot(e.getX() - c.getX() - 0.5, e.getZ() - c.getZ() - 0.5) < 7) return true;
                for (BlockPos c : blocos) if (e.position().distanceTo(Vec3.atCenterOf(c)) < 7) return true;
                return false;
            });
        }

        /** Given up on this trip, or found out of reach before with nothing changed since, also by the task before this one. */
        private boolean largado(ServerPlayer p, ItemEntity e) {
            // A sapling or a stick up on the leaves is not worth a search: it comes along only when it falls by itself.
            if (treesOnly && !material(e.getItem()) && !voando(e) && apoio(p.level(), e) != null) return true;
            if (desistidos.contains(e.getUUID())) return true;
            Bot b = BotManager.botDe(p.getUUID());
            return b != null && b.nav.preso(p, e, true);
        }

        /** Drops of the group that are still on the ground and fit in the backpack. */
        private List<ItemEntity> noChao(ServerPlayer p) {
            if (soltos.isEmpty()) return List.of();
            List<ItemEntity> l = new ArrayList<>(itensPerto(p, soltos));
            l.removeIf(e -> largado(p, e) || !cabe(p, e.getItem()));
            if (!l.isEmpty()) {
                chaoEm = l.get(0).position();
                chaoDim = p.level().dimension();
            } else if (ticks >= esperaChao && (chaoDim == null || chaoDim == p.level().dimension())
                    && p.position().distanceTo(Vec3.atCenterOf(soltos.get(soltos.size() - 1))) < 48) {
                soltos.clear();
                chaoEm = null;
            }
            return l;
        }

        private int naoCabem(ServerPlayer p) {
            int n = 0;
            for (ItemEntity e : itensPerto(p, broken)) if (!cabe(p, e.getItem())) n += e.getItem().getCount();
            return n;
        }

        /** After a pause or a death: give the drops a moment to load, or walk back to where they were seen. True while busy. */
        private boolean esperarOuVoltarAoChao(Bot b, ServerPlayer p) {
            if (soltos.isEmpty() || !noChao(p).isEmpty() || soltos.isEmpty()) return false;
            if (ticks < esperaChao) return true;
            double d = chaoEm == null || chaoDim != p.level().dimension() ? -1 : p.position().distanceTo(chaoEm);
            if (d < 0 || d > 160) {
                soltos.clear(); // too far, or in another dimension: the backpack check at the end mines what is missing
                chaoEm = null;
                return false;
            }
            if (d < 48) return false;
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("VOLTA_AOS_ITENS tarefa={} em {} a {} blocos", taskId, fmt(BlockPos.containing(chaoEm)), Math.round(d));
            b.nav.go(PathSearch.near(chaoEm.x, chaoEm.y, chaoEm.z, 4), true);
            phase = 8;
            return true;
        }

        /** Why the drops cannot wait for the rest of the group, null when they can. */
        private String motivoJa(ServerPlayer p, List<ItemEntity> chao, double[] parada) {
            if (chao.isEmpty()) return null;
            double inimigo = Double.MAX_VALUE;
            for (var m : p.level().getEntitiesOfClass(net.minecraft.world.entity.Mob.class, p.getBoundingBox().inflate(GrupoMina.INIMIGO),
                    m -> m.isAlive() && m instanceof net.minecraft.world.entity.monster.Enemy && (!(m instanceof net.minecraft.world.entity.NeutralMob) || m.getTarget() == p)))
                inimigo = Math.min(inimigo, m.distanceTo(p));
            return GrupoMina.motivoJa(fotos(p, chao), inimigo, Inv.freeSlots(p), parada);
        }

        /** The drops with what is around each: lava, fire, cactus or the void close by, and water that carries them away. */
        private static List<GrupoMina.Item> fotos(ServerPlayer p, List<ItemEntity> chao) {
            ServerLevel lvl = p.level();
            World w = new World(lvl);
            AABB box = chao.get(0).getBoundingBox();
            for (ItemEntity e : chao) box = box.minmax(e.getBoundingBox());
            box = box.inflate(GrupoMina.PERIGO);
            boolean espalhado = box.getXsize() * box.getYsize() * box.getZsize() > 30000; // too much to look at: do not wait
            List<BlockPos> ruins = new ArrayList<>();
            if (!espalhado) for (BlockPos c : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ))) {
                BlockState s = w.state(c);
                if (s != null && !s.isAir() && (World.isLava(s) || s.getBlock() instanceof net.minecraft.world.level.block.BaseFireBlock
                        || s.getBlock() instanceof net.minecraft.world.level.block.CactusBlock)) ruins.add(c.immutable());
            }
            List<GrupoMina.Item> out = new ArrayList<>();
            for (ItemEntity e : chao) {
                BlockPos c = e.blockPosition();
                boolean perigo = espalhado || vazioPerto(w, c);
                for (BlockPos r : ruins) perigo |= Math.max(Math.abs(r.getX() - c.getX()), Math.max(Math.abs(r.getY() - c.getY()), Math.abs(r.getZ() - c.getZ()))) <= GrupoMina.PERIGO;
                var f = lvl.getFluidState(c);
                boolean corrente = f.is(net.minecraft.tags.FluidTags.WATER) && f.getFlow(lvl, c).horizontalDistanceSqr() > 1e-4;
                out.add(new GrupoMina.Item(e.getX(), e.getY(), e.getZ(), e.getAge(), corrente, perigo));
            }
            return out;
        }

        /** A column beside it falls out of the world. */
        private static boolean vazioPerto(World w, BlockPos c) {
            for (Direction d : Direction.Plane.HORIZONTAL) for (int i = 0; i <= GrupoMina.PERIGO; i++) {
                int x = c.getX() + d.getStepX() * i, z = c.getZ() + d.getStepZ() * i, y = c.getY();
                while (y >= w.level.getMinY() && w.air(x, y, z)) y--;
                if (y < w.level.getMinY()) return true;
            }
            return false;
        }

        private void recolher(Bot b, ServerPlayer p, String motivo, List<ItemEntity> chao) {
            b.nav.stop(p);
            recolhendo = true;
            piso = -Double.MAX_VALUE;
            contouPerda.clear();
            motivoRecolha = motivo;
            posicao = null;
            posTentadas.clear();
            posFalhas = 0;
            collectTicks = 0;
            chasing = null;
            itensAntes = Integer.MAX_VALUE;
            menorDist = Double.MAX_VALUE;
            phase = 3;
            // One of these for each log from up a tower would only fill the log.
            if (!motivo.equals("alto")) com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("RECOLHE_GRUPO tarefa={} motivo={} itens={} blocos={} minerados={}/{}", taskId, motivo,
                    chao.stream().mapToInt(e -> e.getItem().getCount()).sum(), soltos.size(), mined, want);
        }

        /** Goes to the cell that takes the most drops, then the next one; a drop alone is fetched as before. */
        private void recolherGrupo(Bot b, ServerPlayer p, ServerLevel lvl) {
            List<ItemEntity> chao = noChao(p).stream().filter(e -> e.getY() >= piso).toList();
            if (chao.isEmpty()) {
                b.nav.stop(p);
                recolhendo = false;
                phase = 0;
                return;
            }
            ItemEntity perto = chao.get(0);
            for (ItemEntity e : chao) if (e.distanceTo(p) < perto.distanceTo(p)) perto = e;
            if (chao.size() < itensAntes || perto.distanceTo(p) < menorDist - 1) {
                collectTicks = 0;
                itensAntes = chao.size();
                menorDist = perto.distanceTo(p);
            }
            if (++collectTicks > 200) {
                for (ItemEntity e : chao) {
                    desistidos.add(e.getUUID());
                    perdeuDali(e);
                }
                com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("COLETA_DESISTE tarefa={} itens={} motivo=10 s sem avancar", taskId, chao.size());
                return;
            }
            if (posicao != null) {
                Nav.St st = b.nav.tick(p);
                if (st == Nav.St.WORKING) return;
                boolean falta = GrupoMina.cobertos(pontos(chao), posicao) > 0;
                if (st == Nav.St.ARRIVED && falta && ++esperaNaPos <= 15) return; // a new drop takes 10 ticks to be picked up
                if (st == Nav.St.FAILED) posFalhas++;
                if (st != Nav.St.IDLE) posTentadas.add(posicao);
                posicao = null;
                b.nav.stop(p);
                return;
            }
            if (chasing != null && chao.stream().noneMatch(e -> e.getUUID().equals(chasing))) chasing = null; // got it
            // Gravel still coming down on the drops: do not walk under it.
            if (chasing == null && !lvl.getEntitiesOfClass(net.minecraft.world.entity.item.FallingBlockEntity.class, perto.getBoundingBox().inflate(1, 8, 1)).isEmpty()) return;
            if (chasing == null && soltarDaFolha(b, p, lvl)) return;
            boolean pressa = motivoRecolha.equals("perigo") || motivoRecolha.equals("corrente");
            List<ItemEntity> parados = chao.stream().filter(e -> !voando(e)).toList();
            // The last one is still falling: let it land, so one trip takes them all.
            if (chasing == null && !pressa && parados.size() < chao.size() && collectTicks <= (parados.isEmpty() ? 40 : 12)) return;
            if (chasing == null && posFalhas < 2 && parados.size() > 1) {
                posicao = GrupoMina.melhorPosicao(pontos(parados), celulas(new World(lvl), parados), p.getX(), p.getY(), p.getZ());
                if (posicao != null) {
                    // Without digging or placing: a task's material is never spent on picking up. When that is not enough, one by one.
                    esperaNaPos = 0;
                    b.nav.go(PathSearch.near(posicao.x() + 0.5, posicao.y(), posicao.z() + 0.5, 0.4), false);
                    return;
                }
            }
            ItemEntity it = perto;
            if (caindo(it)) return;
            if (!it.getUUID().equals(chasing) || b.nav.state() != Nav.St.WORKING) {
                b.nav.pegar(p, it, true);
                chasing = it.getUUID();
            }
            if (b.nav.tick(p) == Nav.St.FAILED) {
                if (esperarCair(it)) return;
                com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("COLETA_DESISTE tarefa={} item em {} motivo=so com material protegido ou sem caminho",
                        taskId, Actions.fmt(it.blockPosition()));
                desistidos.add(it.getUUID());
                perdeuDali(it);
                chasing = null;
            }
        }

        /** A drop given up: the spot it broke that block from (the nearest one, sideways) is not good, once for each trip. */
        private void perdeuDali(ItemEntity e) {
            BlockPos dele = null;
            for (BlockPos c : soltos) if (quebrouDe.containsKey(c) && (dele == null
                    || Math.hypot(e.getX() - c.getX() - 0.5, e.getZ() - c.getZ() - 0.5) < Math.hypot(e.getX() - dele.getX() - 0.5, e.getZ() - dele.getZ() - 0.5))) dele = c;
            if (dele != null && contouPerda.add(quebrouDe.get(dele))) semColeta.merge(quebrouDe.get(dele), 1, Integer::sum);
        }

        private static List<GrupoMina.Item> pontos(List<ItemEntity> l) {
            return l.stream().map(e -> new GrupoMina.Item(e.getX(), e.getY(), e.getZ(), 0, false, false)).toList();
        }

        /** Cells around the drops where it can stand, away from lava. */
        private Set<GrupoMina.Cel> celulas(World w, List<ItemEntity> itens) {
            Set<GrupoMina.Cel> out = new HashSet<>();
            for (ItemEntity e : itens) {
                BlockPos c = e.blockPosition();
                for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) for (int dy = -2; dy <= 0; dy++) {
                    int x = c.getX() + dx, y = c.getY() + dy, z = c.getZ() + dz;
                    var cel = new GrupoMina.Cel(x, y, z);
                    if (!posTentadas.contains(cel) && w.standable(x, y, z) && !w.touchesLava(x, y, z)) out.add(cel);
                }
            }
            return out;
        }

        /** Water next to the block: mining it means swimming, which is where it used to drown. */
        private static int wet(World w, BlockPos c) {
            for (Direction d : Direction.values()) if (w.water(c.getX() + d.getStepX(), c.getY() + d.getStepY(), c.getZ() + d.getStepZ())) return 1;
            return 0;
        }

        /** After a log of a real tree (one with natural leaves) breaks, queues the rest of that tree. */
        private void queueTree(ServerLevel lvl, BlockPos from) {
            java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>();
            List<BlockPos> logs = new ArrayList<>();
            Set<Long> seen = new HashSet<>();
            q.add(from);
            seen.add(from.asLong());
            boolean leaves = false;
            while (!q.isEmpty() && seen.size() < 1200) {
                BlockPos c = q.poll();
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            BlockPos n = c.offset(dx, dy, dz);
                            if (n.getY() < from.getY() || Math.abs(n.getX() - from.getX()) > 7 || Math.abs(n.getZ() - from.getZ()) > 7) continue;
                            if (!seen.add(n.asLong())) continue;
                            BlockState s = lvl.getBlockState(n);
                            if (s.is(net.minecraft.tags.BlockTags.LEAVES)) {
                                if (s.hasProperty(net.minecraft.world.level.block.LeavesBlock.PERSISTENT)
                                        && !s.getValue(net.minecraft.world.level.block.LeavesBlock.PERSISTENT)) leaves = true;
                            } else if (s.is(net.minecraft.tags.BlockTags.LOGS) && logs.size() < 64 && !creditoDe.contains(n.asLong())
                                    && !Construcoes26.registrado(lvl, n)) {
                                logs.add(n);
                                q.add(n);
                            }
                        }
                    }
                }
            }
            // Logs without natural leaves are a build (a house, a fence of logs): never take those apart. The leaves may also
            // just not touch the logs, or be higher than it looked: then each log is judged by the rule that let it cut this one
            // (the tree was never on the list, so each log looked like the last one).
            if (!leaves && !emGrupo()) return;
            // On the list nobody looks at them again, and a cabin may stand against the tree: each one now.
            boolean copa = leaves;
            logs.removeIf(l -> copa ? !Arvores.semObra(lvl, l, creditoDe) : !Arvores.cortar(lvl, l, creditoDe, troncosDaTarefa));
            logs.sort((a, c) -> Integer.compare(a.getY(), c.getY()));
            List<BlockPos> add = new ArrayList<>();
            for (BlockPos l : logs) if (treeSeen.add(l.asLong())) add.add(l);
            List<BlockPos> all = new ArrayList<>(tree);
            all.addAll(add);
            all.sort((a, c) -> Integer.compare(a.getY(), c.getY()));
            tree.clear();
            tree.addAll(all);
        }

        /** The high log cannot be reached from the ground: stand under it and build a pillar of dirt or cobblestone. */
        private boolean startClimb(Bot b, ServerPlayer p) {
            if (Inv.find(p, Inv.colocavel(p)) < 0) {
                climbErr = " Logs at the top were out of reach; carry dirt or cobblestone so I can pillar up to them.";
                return false;
            }
            World w = new World(p.level());
            int x = target.getX(), z = target.getZ();
            int y = target.getY() - 1;
            while (y > target.getY() - 14 && w.passable(x, y, z)) y--;
            if (!w.floor(x, y, z) || !w.passable(x, y + 1, z) || !w.passable(x, y + 2, z)) return false;
            stand = new BlockPos(x, y + 1, z);
            if (stand.getY() + 13 < target.getY()) return false;
            b.nav.go(PathSearch.near(x + 0.5, stand.getY(), z + 0.5, 0.4), true);
            climbTicks = 0;
            phase = 5;
            return true;
        }

        private void climb(Bot b, ServerPlayer p) {
            ServerLevel lvl = p.level();
            if (!lvl.getBlockState(target).is(net.minecraft.tags.BlockTags.LOGS)) {
                phase = 0;
                return;
            }
            if (++climbTicks > 20 * 40) {
                skip.add(target.asLong());
                phase = 0;
                return;
            }
            if (b.nav.state() == Nav.St.WORKING) {
                Nav.St st = b.nav.tick(p);
                if (st == Nav.St.FAILED) {
                    skip.add(target.asLong());
                    phase = 0;
                }
                return;
            }
            if (Body.eyeDist(p, target) <= 4.3) {
                b.nav.stop(p);
                digger = new Body.Digger(target).coletar();
                phase = 2;
                return;
            }
            int top = stand.getY() + pillar.size();
            World w = new World(lvl);
            if (pillar.size() >= 12 || !w.passable(stand.getX(), top + 2, stand.getZ())) {
                // Head against leaves: clear them, otherwise give up on this log.
                BlockPos head = new BlockPos(stand.getX(), top + 2, stand.getZ());
                if (lvl.getBlockState(head).is(net.minecraft.tags.BlockTags.LEAVES) && pillar.size() < 12) {
                    if (digger == null || !digger.pos.equals(head)) digger = new Body.Digger(head);
                    int r = digger.tick(p, new StringBuilder());
                    if (r != 0) digger = null;
                    if (r < 0) {
                        skip.add(target.asLong());
                        phase = 0;
                    }
                    return;
                }
                skip.add(target.asLong());
                phase = 0;
                return;
            }
            double cx = stand.getX() + 0.5, cz = stand.getZ() + 0.5;
            double off = Math.hypot(cx - p.getX(), cz - p.getZ());
            if (off > 0.25) {
                if (off > 2) {
                    b.nav.go(PathSearch.near(cx, top, cz, 0.4), true);
                    return;
                }
                Body.face(p, cx, cz);
                p.zza = 0.3f;
                return;
            }
            Boolean reservado = Inv.holdEntulho(p);
            if (reservado == null) {
                climbErr = " Ran out of dirt or cobblestone while climbing to the top logs.";
                skip.add(target.asLong());
                phase = 0;
                return;
            }
            Body.setRot(p, p.getYRot(), 90);
            if (p.onGround()) p.setJumping(true);
            if (p.getY() >= top + 1.0) {
                BlockPos at = new BlockPos(stand.getX(), top, stand.getZ());
                Inv.prepararColoca("torre", reservado);
                if (Body.place(p, at) == null) {
                    pillar.add(at);
                    b.dug.remove(at.asLong());
                }
            }
        }

        /** Takes the pillar down from the top, dropping onto each block below. */
        private void descend(Bot b, ServerPlayer p) {
            if (pillar.isEmpty()) {
                phase = 0;
                return;
            }
            BlockPos topBlock = pillar.get(pillar.size() - 1);
            ServerLevel lvl = p.level();
            if (lvl.getBlockState(topBlock).canBeReplaced() || Construcoes26.deOutro(lvl, topBlock)) {
                pillar.remove(pillar.size() - 1);
                return;
            }
            if (Body.eyeDist(p, topBlock) > 4.5) {
                if (b.nav.state() != Nav.St.WORKING) b.nav.go(PathSearch.reach(new World(lvl), topBlock, 4.2), true);
                if (b.nav.tick(p) == Nav.St.FAILED) pillar.clear();
                return;
            }
            b.nav.stop(p);
            if (!p.onGround()) return;
            if (digger == null || !digger.pos.equals(topBlock)) digger = new Body.Digger(topBlock);
            int r = digger.tick(p, new StringBuilder());
            if (r == 0) return;
            digger = null;
            b.dug.remove(topBlock.asLong());
            pillar.remove(pillar.size() - 1);
        }

        @Override
        void ok(String r) {
            super.ok(r + climbErr);
        }

        @Override
        void cleanup(Bot b, ServerPlayer p) {
            if (digger != null) digger.cancel(p);
            super.cleanup(b, p);
        }
    }

    static final class BreakAt extends Action {
        private final BlockPos pos;
        private Body.Digger digger;
        /** Its own walk: one left over from somebody else (picking up a drop) ends somewhere else, "out of reach". */
        private PathSearch.Goal indo;

        /** Only walks and digs to get there, never builds up: taking scaffolding down must not add new scaffolding. */
        private boolean noBuild;

        BreakAt(BlockPos pos) {
            super("break_block");
            this.pos = pos;
        }

        BreakAt noBuild() {
            noBuild = true;
            return this;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            snapshot(p);
            BlockState s = p.level().getBlockState(pos);
            if (digger == null && s.isAir()) {
                ok("there is nothing at " + fmt(pos));
                return;
            }
            if (digger == null && !s.getFluidState().isEmpty() && s.getCollisionShape(p.level(), pos).isEmpty()) {
                fail("that is " + Inv.id(s.getBlock()) + " at " + fmt(pos) + ", a liquid cannot be broken. To get rid of it, place a block into it "
                        + "with place_block (dirt or cobblestone), or scoop a source with an empty bucket (use_block)");
                return;
            }
            if (digger == null) {
                boolean anda = indo != null && b.nav.indoPara(indo) && b.nav.state() == Nav.St.WORKING, daqui = !anda && PathSearch.alcanca(p, pos, 4.5);
                if (!anda && !daqui) b.nav.go(indo = PathSearch.reach(new World(p.level()), pos, 4.2), !noBuild);
                if (daqui) {
                    b.nav.stop(p);
                    digger = new Body.Digger(pos).limpando();
                } else {
                    Nav.St st = b.nav.tick(p);
                    if (st == Nav.St.ARRIVED) {
                        b.nav.stop(p);
                        digger = new Body.Digger(pos).limpando();
                    } else if (st == Nav.St.FAILED) {
                        fail("could not reach " + fmt(pos) + " (" + b.nav.error + ")");
                    }
                    return;
                }
            }
            StringBuilder why = new StringBuilder();
            int r = digger.tick(p, why);
            if (r > 0) ok("broke " + Inv.id(s.getBlock()) + " at " + fmt(pos) + "." + gained(p));
            else if (r < 0) fail(why.toString());
        }
    }

    static final class Place extends Action {
        private final Predicate<ItemStack> item;
        private final String what;
        private final BlockPos pos;
        /** Where to stand while placing, for blocks that face the player like beds. Null for anywhere close. */
        private final BlockPos stand;

        Place(Predicate<ItemStack> item, String what, BlockPos pos) {
            this(item, what, pos, null);
        }

        Place(Predicate<ItemStack> item, String what, BlockPos pos, BlockPos stand) {
            super("place_block");
            this.item = item;
            this.what = what;
            this.pos = pos;
            this.stand = stand;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            if (Inv.find(p, item) < 0) {
                fail("I have no " + what);
                return;
            }
            boolean inside = p.getBoundingBox().intersects(new AABB(pos));
            boolean away = stand != null && Math.hypot(p.getX() - stand.getX() - 0.5, p.getZ() - stand.getZ() - 0.5) > 0.6;
            if (Body.eyeDist(p, pos) > 4.5 || inside || away) {
                if (b.nav.state() != Nav.St.WORKING) {
                    World w = new World(p.level());
                    PathSearch.Goal near = stand != null ? PathSearch.near(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5, 0.5)
                            : PathSearch.near(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, 3.2);
                    b.nav.go(new PathSearch.Goal() {
                        @Override public boolean reached(int x, int y, int z) {
                            boolean overlap = x == pos.getX() && z == pos.getZ() && (y == pos.getY() || y + 1 == pos.getY());
                            return !overlap && near.reached(x, y, z);
                        }

                        @Override public double h(int x, int y, int z) {
                            return near.h(x, y, z);
                        }
                    }, true);
                }
                Nav.St st = b.nav.tick(p);
                if (st == Nav.St.FAILED) fail("could not get close to " + fmt(pos) + " (" + b.nav.error + ")");
                if (st != Nav.St.ARRIVED) return;
                b.nav.stop(p);
            }
            Inv.hold(p, item);
            String err = Body.place(p, pos);
            if (err == null) ok("placed " + Inv.id(p.level().getBlockState(pos).getBlock()) + " at " + fmt(pos));
            else fail(explain(p, pos, err));
        }

        /** Turns a placing error into something Claude can act on instead of retrying the same spot. */
        static String explain(ServerPlayer p, BlockPos pos, String err) {
            ServerLevel lvl = p.level();
            BlockState there = lvl.getBlockState(pos);
            if (err.startsWith("something is already there")) {
                String id = Inv.id(there.getBlock());
                ItemStack held = p.getMainHandItem();
                boolean same = !held.isEmpty() && held.getItem() == there.getBlock().asItem();
                return "there is already " + id + " at " + fmt(pos) + (same ? ", so that spot is done" : ", break it first if it must go")
                        + "." + freeAround(lvl, pos);
            }
            if (err.startsWith("nothing solid")) {
                return "nothing solid touches " + fmt(pos) + " to place against (blocks cannot float). Place one below it first, at "
                        + fmt(pos.below()) + ", or build from the ground up (the build tool does it in order)";
            }
            return err;
        }

        private static String freeAround(ServerLevel lvl, BlockPos pos) {
            List<String> free = new ArrayList<>();
            for (Direction d : new Direction[]{Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
                BlockPos n = pos.relative(d);
                if (lvl.getBlockState(n).canBeReplaced()) free.add(fmt(n) + " (" + d.getName() + ")");
            }
            return free.isEmpty() ? "" : " Free spots next to it: " + String.join(", ", free) + ".";
        }
    }

    // Items

    static final class Collect extends Action {
        private final Predicate<ItemStack> filter;
        private final int radius;
        private final Set<UUID> skip = new HashSet<>();
        private UUID chasing;

        Collect(Predicate<ItemStack> filter, int radius) {
            super("collect_items");
            this.filter = filter;
            this.radius = radius;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            snapshot(p);
            if (ticks > 20 * 60) {
                ok("stopped collecting after a minute." + gained(p));
                return;
            }
            if (Inv.freeSlots(p) == 0) {
                ok("inventory full." + gained(p));
                return;
            }
            List<ItemEntity> items = p.level().getEntitiesOfClass(ItemEntity.class, p.getBoundingBox().inflate(radius),
                    e -> e.isAlive() && !skip.contains(e.getUUID()) && filter.test(e.getItem()));
            if (items.isEmpty()) {
                ok("nothing left to pick up." + gained(p));
                return;
            }
            ItemEntity it = items.get(0);
            for (ItemEntity e : items) if (e.distanceTo(p) < it.distanceTo(p)) it = e;
            status = items.size() + " items around";
            if (!it.getUUID().equals(chasing) || b.nav.state() != Nav.St.WORKING) {
                b.nav.pegar(p, it, true);
                chasing = it.getUUID();
            }
            Nav.St st = b.nav.tick(p);
            if (st == Nav.St.FAILED) skip.add(it.getUUID());
        }
    }

    static final class Give extends Action {
        private final Predicate<ItemStack> item;
        private final String what;
        private final int count;
        private final UUID to;

        private int dados;
        /** Not the owner: only what is to spare (TaskQueue.sobraPara). */
        private UUID soLivre;

        Give soLivre(UUID quem) {
            soLivre = quem;
            return this;
        }

        @Override
        public int unidades() {
            return dados;
        }

        Give(Predicate<ItemStack> item, String what, int count, UUID to) {
            super(to == null ? "drop" : "give");
            this.item = item;
            this.what = what;
            this.count = count;
            this.to = to;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            int have = Inv.count(p, item);
            if (have == 0) {
                fail("I have no " + what);
                return;
            }
            if (soLivre != null && (have = Math.min(have, b.tasks.sobraPara(soLivre, what, p))) <= 0) {
                fail("I have no " + what + " to spare: it is in use, or for " + b.rec.ownerName);
                return;
            }
            Entity target = null;
            if (to != null) {
                target = b.server.getPlayerList().getPlayer(to);
                if (target == null || target.level() != p.level()) {
                    fail("they are not here");
                    return;
                }
                if (p.distanceTo(target) > 2.8) {
                    if (b.nav.state() != Nav.St.WORKING) b.nav.go(PathSearch.near(target.getX(), target.getY(), target.getZ(), 2.0), false);
                    Nav.St st = b.nav.tick(p);
                    if (st == Nav.St.FAILED) fail("could not reach them (" + b.nav.error + ")");
                    if (ticks > 20 * 40) fail("could not reach them in time");
                    return;
                }
                b.nav.stop(p);
                Body.lookAt(p, target);
            } else {
                Body.setRot(p, p.getYRot(), 50f);
            }
            int n = 0;
            java.util.Map<String, Integer> antes = Inv.summary(p);
            for (ItemStack s : Inv.take(p, item, Math.min(count, have))) {
                n += s.getCount();
                p.drop(s, false, true);
            }
            dados = n;
            if (b.rec.owner.equals(to)) b.tasks.deuAoDono(antes, Inv.summary(p));
            ok((to == null ? "dropped " : "threw to " + target.getName().getString() + " ") + n + " " + what);
        }
    }

    static final class Eat extends Action {
        private final Predicate<ItemStack> filter;
        private boolean started;
        private String ate = "";

        @Override
        boolean watched() {
            return false;
        }

        Eat(Predicate<ItemStack> filter) {
            super("eat");
            this.filter = filter;
        }

        @Override
        boolean interruptible() {
            return false;
        }

        /** Pieces of good food carried (no rotten flesh or spider eyes). */
        static int goodFood(ServerPlayer p) {
            int n = 0;
            for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
                ItemStack s = p.getInventory().getItem(i);
                if (BotCompat.nutrition(s) > 0 && !BotCompat.harmfulFood(s)) n += s.getCount();
            }
            return n;
        }

        /** Foods whose only bad effect is a short hunger: rotten flesh and raw chicken. Fine when it has to heal. */
        static boolean mildBad(ItemStack s) {
            String id = Inv.id(s.getItem());
            return id.equals("minecraft:rotten_flesh") || id.equals("minecraft:chicken");
        }

        /**
         * Starving, or hurt with too little food to heal (health only comes back with food 18 or more): then rotten flesh
         * is worth it, like a player eats it in a cave. Poisonous food stays out unless asked for by name.
         */
        static boolean mayEatBad(ServerPlayer p) {
            int f = p.getFoodData().getFoodLevel();
            return f <= 6 || p.getHealth() <= 12 && f < 18;
        }

        static int bestFood(ServerPlayer p, Predicate<ItemStack> filter, boolean starving) {
            int best = -1;
            int bestScore = Integer.MIN_VALUE;
            for (int i = 0; i < 36; i++) {
                ItemStack s = p.getInventory().getItem(i);
                int n = BotCompat.nutrition(s);
                if (n <= 0 || (filter != null && !filter.test(s))) continue;
                boolean bad = BotCompat.harmfulFood(s);
                // The score of bad food is below zero, so the old start value of -1 never let it be picked, not even by name.
                if (bad && filter == null && !(starving && mildBad(s))) continue;
                int score = n * 10 - (bad ? 50 : 0) - (Inv.id(s.getItem()).contains("golden") ? 40 : 0);
                if (score > bestScore) {
                    bestScore = score;
                    best = i;
                }
            }
            return best;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            p.zza = 0;
            if (!started) {
                int slot = bestFood(p, filter, mayEatBad(p));
                if (slot < 0) {
                    fail("I have nothing good to eat");
                    return;
                }
                ItemStack s = p.getInventory().getItem(slot);
                if (!p.canEat(false) && !BotCompat.harmfulFood(s) && !Inv.id(s.getItem()).contains("golden")) {
                    fail("I am not hungry (food " + p.getFoodData().getFoodLevel() + "/20)");
                    return;
                }
                Inv.select(p, slot);
                ate = Inv.id(s.getItem()).replace("minecraft:", "");
                p.gameMode.useItem(p, p.level(), p.getMainHandItem(), InteractionHand.MAIN_HAND);
                started = true;
                if (!p.isUsingItem()) fail("could not eat " + ate);
                return;
            }
            if (!p.isUsingItem()) ok("ate " + ate + ", food " + p.getFoodData().getFoodLevel() + "/20, health " + Math.round(p.getHealth()) + "/20");
            else if (ticks > 100) {
                p.stopUsingItem();
                fail("eating took too long");
            }
        }
    }

    /** Fishes with a rod from the shore: finds open water, stands next to it, casts into it and reels in on a bite. */
    static final class Fish extends Action {
        private static final Predicate<ItemStack> ROD = s -> s.getItem() instanceof net.minecraft.world.item.FishingRodItem;
        private static final Predicate<ItemStack> FISH = s -> s.is(net.minecraft.tags.ItemTags.FISHES);
        private final int want;
        private final int radius;
        private final Set<Long> bad = new HashSet<>();
        private int phase;
        private BlockPos water, stand;
        private int startFish = -1;
        private int castAt, inWater, misses, fails, reels, wait;
        private double extra;

        @Override
        boolean watched() {
            return false;
        }

        private int pescados;

        @Override
        public int unidades() {
            return pescados;
        }

        Fish(int want, int radius) {
            super("fish");
            this.want = want;
            this.radius = radius;
        }

        private int got(ServerPlayer p) {
            return Inv.count(p, FISH) - startFish;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            snapshot(p);
            if (startFish < 0) startFish = Inv.count(p, FISH);
            int got = got(p);
            pescados = Math.max(0, got); // the backpack can go below the start when it eats fish
            status = got + "/" + want + " fish";
            if (got >= want) {
                ok("caught " + got + " fish in " + reels + " tries." + gained(p));
                return;
            }
            if (ticks > Math.min(20 * 60 * 60, want * 20 * 90 + 1200)) {
                ok("stopped after a long time fishing, caught " + got + " fish in " + reels + " tries." + gained(p));
                return;
            }
            if (Inv.find(p, ROD) < 0) {
                String r = "I have no fishing rod" + (reels > 0 ? " left (it broke), caught " + got + " fish." : ". Craft one: 3 sticks and 2 string (spiders drop string).");
                if (got > 0) ok(r + gained(p));
                else fail(r);
                return;
            }
            if (Inv.freeSlots(p) == 0) {
                ok("inventory full, caught " + got + " fish." + gained(p));
                return;
            }
            switch (phase) {
                case 0 -> findSpot(b, p);
                case 1 -> {
                    Nav.St st = b.nav.tick(p);
                    if (st == Nav.St.ARRIVED || st == Nav.St.IDLE && p.distanceToSqr(Vec3.atBottomCenterOf(stand)) < 1) {
                        b.nav.stop(p);
                        misses = 0;
                        extra = 0;
                        phase = 2;
                    } else if (st == Nav.St.IDLE) {
                        b.nav.go(PathSearch.near(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5, 0.4), true);
                    } else if (st == Nav.St.FAILED) {
                        bad.add(water.asLong());
                        if (++fails > 6) fail("could not get to the water's edge (" + b.nav.error + ")." + gained(p));
                        phase = 0;
                    }
                }
                case 2 -> {
                    if (p.distanceToSqr(Vec3.atBottomCenterOf(stand)) > 2.5) {
                        b.nav.go(PathSearch.near(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5, 0.4), false);
                        phase = 1;
                        return;
                    }
                    if (wait-- > 0) return;
                    if (p.fishing != null) {
                        phase = 3;
                        return;
                    }
                    Inv.hold(p, ROD);
                    aim(p);
                    p.gameMode.useItem(p, p.level(), p.getMainHandItem(), InteractionHand.MAIN_HAND);
                    p.swing(InteractionHand.MAIN_HAND, true);
                    castAt = ticks;
                    inWater = 0;
                    phase = 3;
                }
                case 3 -> {
                    var hook = p.fishing;
                    if (hook == null || !hook.isAlive()) {
                        // Pulled back by something else (a fight changed the held item).
                        wait = 10;
                        phase = 2;
                        return;
                    }
                    Body.lookAt(p, hook.position());
                    if (hook.isInWater()) inWater++;
                    boolean landedDry = inWater == 0 && ticks - castAt > 40;
                    if (landedDry) {
                        reel(p);
                        extra += 0.7;
                        if (++misses >= 3) {
                            bad.add(water.asLong());
                            phase = 0;
                        } else {
                            wait = 10;
                            phase = 2;
                        }
                        return;
                    }
                    if (inWater > 5 && (biting(hook) || inWater > 20 && hook.getDeltaMovement().y < -0.15) || hook.getHookedIn() != null
                            || ticks - castAt > 45 * 20) {
                        reel(p);
                        reels++;
                        misses = 0;
                        wait = 15;
                        phase = 2;
                    }
                }
                default -> phase = 0;
            }
        }

        private void reel(ServerPlayer p) {
            Inv.hold(p, ROD);
            p.gameMode.useItem(p, p.level(), p.getMainHandItem(), InteractionHand.MAIN_HAND);
            p.swing(InteractionHand.MAIN_HAND, true);
        }

        /** Open water (a source with air above and more water around), and dry ground 2 to 4 blocks from it. */
        private void findSpot(Bot b, ServerPlayer p) {
            ServerLevel lvl = p.level();
            World w = new World(lvl);
            List<BlockPos> cand = findBlocks(p, st -> st.getFluidState().isSource() && st.getFluidState().is(net.minecraft.tags.FluidTags.WATER)
                    && st.getCollisionShape(lvl, BlockPos.ZERO).isEmpty(), radius, 200, bad);
            for (BlockPos c : cand) {
                if (!lvl.getBlockState(c.above()).isAir()) continue;
                int around = 0;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (w.water(c.getX() + dx, c.getY(), c.getZ() + dz) && lvl.getBlockState(c.offset(dx, 1, dz)).isAir()) around++;
                    }
                }
                if (around < 7) continue;
                BlockPos best = null;
                double bestD = Double.MAX_VALUE;
                for (int r = 2; r <= 4 && best == null; r++) {
                    for (int dx = -r; dx <= r; dx++) {
                        for (int dz = -r; dz <= r; dz++) {
                            if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                            for (int dy = 1; dy <= 2; dy++) {
                                int x = c.getX() + dx, y = c.getY() + dy, z = c.getZ() + dz;
                                if (!w.standable(x, y, z) || w.water(x, y, z) || w.water(x, y - 1, z) || !w.floor(x, y - 1, z)) continue;
                                double d = p.distanceToSqr(x + 0.5, y, z + 0.5);
                                if (d < bestD) {
                                    bestD = d;
                                    best = new BlockPos(x, y, z);
                                }
                            }
                        }
                    }
                }
                if (best == null) {
                    bad.add(c.asLong());
                    continue;
                }
                water = c;
                stand = best;
                b.nav.go(PathSearch.near(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5, 0.4), true);
                phase = 1;
                return;
            }
            fail("no open water (at least 3x3, with dry ground next to it) found within " + radius + " blocks of " + here(p)
                    + ". Explore to a river, lake or the sea and fish again." + gained(p));
        }

        /** Faces the water and picks the pitch whose simulated cast lands on it. */
        private void aim(ServerPlayer p) {
            double tx = water.getX() + 0.5, tz = water.getZ() + 0.5;
            Body.face(p, tx, tz);
            double dist = Math.hypot(tx - p.getX(), tz - p.getZ()) + extra;
            double drop = water.getY() + 0.9 - p.getEyeY();
            float best = 30;
            double bestErr = Double.MAX_VALUE;
            for (int pitch = -45; pitch <= 80; pitch++) {
                double e = Math.abs(castDist(pitch, drop) - dist);
                if (e < bestErr) {
                    bestErr = e;
                    best = pitch;
                }
            }
            Body.setRot(p, p.getYRot(), best);
        }

        /** Horizontal distance a cast travels before falling to drop (relative to the eyes), FishingHook physics. */
        static double castDist(double pitchDeg, double drop) {
            double t = Math.tan(Math.toRadians(pitchDeg));
            double m = Math.sqrt(1 + t * t);
            double f = 0.6 / m + 0.5;
            double vx = f, vy = Math.max(-5, Math.min(5, -t)) * f, x = 0.3, y = 0;
            for (int i = 0; i < 200; i++) {
                vy -= 0.03;
                x += vx;
                y += vy;
                if (y <= drop) return x;
                vx *= 0.92;
                vy *= 0.92;
            }
            return x;
        }

        private static net.minecraft.network.syncher.EntityDataAccessor<Boolean> bitingKey;
        private static boolean lookedUp;

        /** The hook's synced "biting" flag, found by type so it works under any mappings. */
        @SuppressWarnings("unchecked")
        static boolean biting(net.minecraft.world.entity.projectile.FishingHook h) {
            if (!lookedUp) {
                lookedUp = true;
                try {
                    for (java.lang.reflect.Field f : net.minecraft.world.entity.projectile.FishingHook.class.getDeclaredFields()) {
                        if (!java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType() != net.minecraft.network.syncher.EntityDataAccessor.class) continue;
                        f.setAccessible(true);
                        var acc = (net.minecraft.network.syncher.EntityDataAccessor<Object>) f.get(null);
                        if (h.getEntityData().get(acc) instanceof Boolean) bitingKey = (net.minecraft.network.syncher.EntityDataAccessor<Boolean>) (Object) acc;
                    }
                } catch (Throwable t) {
                    bitingKey = null;
                }
            }
            try {
                return bitingKey != null && h.getEntityData().get(bitingKey);
            } catch (Throwable t) {
                return false;
            }
        }

        @Override
        void cleanup(Bot b, ServerPlayer p) {
            if (p.fishing != null) p.fishing.discard();
            super.cleanup(b, p);
        }
    }

    static final class UseItem extends Action {
        private final Predicate<ItemStack> item;
        private final Vec3 lookAt;
        private final UUID lookEntity;
        private boolean started;
        private int release;

        @Override
        boolean watched() {
            return false;
        }

        UseItem(Predicate<ItemStack> item, Vec3 lookAt, UUID lookEntity) {
            super("use_item");
            this.item = item;
            this.lookAt = lookAt;
            this.lookEntity = lookEntity;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            p.zza = 0;
            if (!started) {
                if (item != null && !Inv.hold(p, item)) {
                    fail("I do not have that item");
                    return;
                }
                Entity e = entity(p, lookEntity);
                if (e != null) Body.lookAt(p, e);
                else if (lookAt != null) Body.lookAt(p, lookAt);
                ItemStack held = p.getMainHandItem();
                String name = held.isEmpty() ? "empty hand" : Inv.id(held.getItem());
                InteractionResult r = p.gameMode.useItem(p, p.level(), held, InteractionHand.MAIN_HAND);
                p.swing(InteractionHand.MAIN_HAND, true);
                started = true;
                if (!p.isUsingItem()) {
                    ok("used " + name + " (" + com.kxinha.claudecompanion.Mc.describe(r) + ")");
                    return;
                }
                int d = BotCompat.useDuration(p.getUseItem(), p);
                release = d > 200 ? 22 : d + 5;
                status = "using " + name;
                return;
            }
            Entity e = entity(p, lookEntity);
            if (e != null) Body.lookAt(p, e);
            if (!p.isUsingItem()) {
                ok("finished using it");
            } else if (ticks >= release) {
                p.releaseUsingItem();
                ok("released it");
            }
        }
    }

    // Blocks with a purpose

    /** Gets within reach of a block, then runs once. */
    abstract static class AtBlock extends Action {
        final BlockPos pos;

        AtBlock(String kind, BlockPos pos) {
            super(kind);
            this.pos = pos;
        }

        abstract void act(Bot b, ServerPlayer p);

        /** How close the eyes must be to act, for blocks with a rule of their own; 0 for the usual one (Posto.usa). */
        double alcance(ServerPlayer p) {
            return 0;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            double perto = alcance(p);
            if (b.nav.state() != Nav.St.WORKING && (perto == 0 ? Posto.usa(p, pos) : PathSearch.alcanca(p, pos, perto))) {
                act(b, p);
                return;
            }
            if (b.nav.state() != Nav.St.WORKING) b.nav.go(perto == 0 ? Posto.ate(new World(p.level()), pos) : PathSearch.reach(new World(p.level()), pos, perto - 0.3), true);
            Nav.St st = b.nav.tick(p);
            if (st == Nav.St.ARRIVED) {
                b.nav.stop(p);
                act(b, p);
            } else if (st == Nav.St.FAILED) {
                fail("could not reach " + fmt(pos) + " (" + b.nav.error + ")");
            }
        }
    }

    /** Only gets to where it can use the block. */
    static final class Chegar extends AtBlock {
        Chegar(BlockPos pos) {
            super("go_to", pos);
        }

        @Override
        void act(Bot b, ServerPlayer p) {
            if (Posto.usa(p, pos)) ok("next to " + fmt(pos));
            else fail("cannot use the block at " + fmt(pos) + " from beside it");
        }
    }

    static final class UseBlock extends AtBlock {
        private final Predicate<ItemStack> item;

        UseBlock(BlockPos pos, Predicate<ItemStack> item) {
            super("use_block", pos);
            this.item = item;
        }

        /** The game lets a player lie down only from up to 3 blocks sideways and 2 up or down (too far away). */
        @Override
        double alcance(ServerPlayer p) {
            return p.level().getBlockState(pos).getBlock() instanceof BedBlock ? 2.8 : super.alcance(p);
        }

        @Override
        void act(Bot b, ServerPlayer p) {
            BlockState s = p.level().getBlockState(pos);
            if (item != null && !Inv.hold(p, item)) {
                fail("I do not have that item");
                return;
            }
            if (s.getBlock() instanceof BedBlock) {
                BlockPos head = s.getValue(BedBlock.PART) == BedPart.HEAD ? pos : pos.relative(s.getValue(BedBlock.FACING));
                Body.lookAt(p, Vec3.atCenterOf(head));
                var r = p.startSleepInBed(head);
                if (r.left().isPresent()) {
                    var prob = r.left().get();
                    fail("cannot sleep: " + (prob.message() == null ? "not possible here right now" : prob.message().getString()));
                } else {
                    ok("sleeping in the bed (spawn point set)");
                }
                return;
            }
            InteractionResult r = Body.useOn(p, pos, Body.faceToward(p, pos), false);
            BlockState after = p.level().getBlockState(pos);
            ok("used " + Inv.id(s.getBlock()) + " at " + fmt(pos) + " (" + com.kxinha.claudecompanion.Mc.describe(r) + (after != s ? ", block changed to " + Inv.id(after.getBlock()) : "") + ")");
        }
    }

    static final class ContainerOp extends AtBlock {
        private final String op;
        private final Predicate<ItemStack> filter;
        private final int count;
        /** Asked for by a helper: only a chest the owner freed, looked at again right here. */
        private boolean soLiberado;

        ContainerOp soLiberado(boolean on) {
            soLiberado = on;
            return this;
        }

        ContainerOp(BlockPos pos, String op, Predicate<ItemStack> filter, int count) {
            super("container", pos);
            this.op = op;
            this.filter = filter;
            this.count = count;
        }

        static Container containerAt(ServerLevel lvl, BlockPos pos) {
            BlockState s = lvl.getBlockState(pos);
            if (s.getBlock() instanceof ChestBlock cb) {
                Container c = ChestBlock.getContainer(cb, s, lvl, pos, true);
                if (c != null) return c;
            }
            BlockEntity be = lvl.getBlockEntity(pos);
            return be instanceof Container c ? c : null;
        }

        @Override
        void act(Bot b, ServerPlayer p) {
            snapshot(p);
            Container c = containerAt(p.level(), pos);
            if (c == null) {
                fail("there is no container I can open at " + fmt(pos));
                return;
            }
            if (soLiberado && !Bau.livre(b, p.level(), pos)) {
                fail("the container at " + fmt(pos) + " was not freed by " + b.rec.ownerName);
                return;
            }
            if (c instanceof AbstractFurnaceBlockEntity && !op.equals("list") && !Smelt.permitida(p, pos, b.tasks.regraForno(taskId) > 0 ? 2 : 0)) {
                fail("the furnace at " + fmt(pos) + " is not mine, and nobody told me to touch it");
                return;
            }
            Body.lookAt(p, Vec3.atCenterOf(pos));
            c.startOpen(p);
            b.later(25, () -> c.stopOpen(p));
            switch (op) {
                case "deposit" -> {
                    int left = count, moved = 0;
                    for (int i = 0; i < 36 && left > 0; i++) {
                        ItemStack s = p.getInventory().getItem(i);
                        if (s.isEmpty() || !filter.test(s)) continue;
                        int n = Math.min(left, s.getCount());
                        ItemStack part = s.copyWithCount(n);
                        int put = n - insert(c, part);
                        s.shrink(put);
                        left -= put;
                        moved += put;
                        if (put < n) break;
                    }
                    c.setChanged();
                    ok("stored " + moved + " items." + gained(p) + (left > 0 && moved < count && count < 100000 ? " The container may be full." : ""));
                }
                case "withdraw" -> {
                    int left = count, moved = 0;
                    for (int i = 0; i < c.getContainerSize() && left > 0; i++) {
                        ItemStack s = c.getItem(i);
                        if (s.isEmpty() || !filter.test(s) || soLiberado && !Bau.simples(s)) continue;
                        int n = Math.min(left, s.getCount());
                        ItemStack part = s.copyWithCount(n);
                        if (!p.getInventory().add(part)) {
                            int put = n - part.getCount();
                            s.shrink(put);
                            moved += put;
                            break;
                        }
                        s.shrink(n);
                        left -= n;
                        moved += n;
                    }
                    c.setChanged();
                    ok("took " + moved + " items." + gained(p));
                }
                default -> {
                    StringBuilder sb = new StringBuilder();
                    java.util.Map<String, Integer> m = new java.util.LinkedHashMap<>();
                    for (int i = 0; i < c.getContainerSize(); i++) {
                        ItemStack s = c.getItem(i);
                        if (!s.isEmpty()) m.merge(Inv.id(s.getItem()).replace("minecraft:", ""), s.getCount(), Integer::sum);
                    }
                    m.forEach((k, v) -> sb.append(sb.length() == 0 ? "" : ", ").append(v).append(' ').append(k));
                    ok(m.isEmpty() ? "it is empty (" + c.getContainerSize() + " slots)" : "contains " + sb);
                }
            }
            b.rememberPlace(p, pos, summary(c));
        }

        /** Short contents summary for the place memory, biggest stacks first. */
        static String summary(Container c) {
            java.util.Map<String, Integer> m = new java.util.HashMap<>();
            int used = 0;
            for (int i = 0; i < c.getContainerSize(); i++) {
                ItemStack s = c.getItem(i);
                if (s.isEmpty()) continue;
                used++;
                m.merge(Inv.id(s.getItem()).replace("minecraft:", ""), s.getCount(), Integer::sum);
            }
            if (m.isEmpty()) return "empty";
            List<java.util.Map.Entry<String, Integer>> l = new ArrayList<>(m.entrySet());
            l.sort(java.util.Map.Entry.<String, Integer>comparingByValue().reversed());
            StringBuilder sb = new StringBuilder("has ");
            for (int i = 0; i < Math.min(6, l.size()); i++) sb.append(i == 0 ? "" : ", ").append(l.get(i).getValue()).append(' ').append(l.get(i).getKey());
            if (l.size() > 6) sb.append(" and ").append(l.size() - 6).append(" more kinds");
            return sb.append(used >= c.getContainerSize() ? " (full)" : "").toString();
        }

        /** Puts as much as fits, returns what is left. */
        static int insert(Container c, ItemStack s) {
            for (int i = 0; i < c.getContainerSize() && !s.isEmpty(); i++) {
                ItemStack t = c.getItem(i);
                if (!t.isEmpty() && BotCompat.sameStack(t, s) && c.canPlaceItem(i, s)) {
                    int room = Math.min(t.getMaxStackSize(), c.getMaxStackSize()) - t.getCount();
                    int n = Math.min(room, s.getCount());
                    if (n > 0) {
                        t.grow(n);
                        s.shrink(n);
                    }
                }
            }
            for (int i = 0; i < c.getContainerSize() && !s.isEmpty(); i++) {
                if (c.getItem(i).isEmpty() && c.canPlaceItem(i, s)) {
                    int n = Math.min(s.getCount(), Math.min(s.getMaxStackSize(), c.getMaxStackSize()));
                    c.setItem(i, s.split(n));
                }
            }
            return s.getCount();
        }
    }

    /** Where the usual raw materials come from, keyed by a word in the item id. */
    private static final String[][] SOURCES = {
            {"iron_ingot", "iron ingots: mine iron_ore with a stone pickaxe or better, then smelt the raw_iron"},
            {"iron_nugget", "iron nuggets: craft from an iron ingot"},
            {"gold_ingot", "gold ingots: mine gold_ore with an iron pickaxe, then smelt the raw_gold"},
            {"copper_ingot", "copper ingots: mine copper_ore with a stone pickaxe, then smelt the raw_copper"},
            {"diamond", "diamonds: mine diamond_ore with an iron pickaxe, deep down around y -58 to 16, best near y -59"},
            {"redstone", "redstone: mine redstone_ore with an iron pickaxe, deep underground"},
            {"lapis", "lapis: mine lapis_ore with a stone pickaxe, underground"},
            {"coal", "coal: mine coal_ore with any pickaxe, or smelt a log for charcoal"},
            {"cobblestone", "cobblestone: mine stone with any pickaxe"},
            {"string", "string: kill spiders (night or caves) or break cobwebs"},
            {"feather", "feathers: kill chickens"},
            {"leather", "leather: kill cows"},
            {"wool", "wool: kill or shear sheep"},
            {"bone", "bones: kill skeletons"},
            {"gunpowder", "gunpowder: kill creepers, best with a bow"},
            {"slime_ball", "slime balls: kill slimes in swamps at night or in slime chunks deep down"},
            {"flint", "flint: break gravel, sometimes it drops flint"},
            {"glass", "glass: smelt sand"},
            {"paper", "paper: craft from 3 sugar_cane, it grows next to water"},
            {"book", "books: 3 paper and 1 leather"},
            {"sugar", "sugar: craft from sugar_cane"},
            {"wheat", "wheat: break grass for seeds, plant them on farmland next to water"},
            {"obsidian", "obsidian: pour water on lava source blocks, mine it with a diamond pickaxe"},
            {"ender_pearl", "ender pearls: kill endermen or trade with cleric villagers"},
            {"blaze_rod", "blaze rods: kill blazes in a nether fortress"},
            {"clay_ball", "clay: break clay blocks at the bottom of rivers, lakes and swamps"},
            {"brick", "bricks: smelt clay balls"},
            {"sand", "sand: dig it on beaches, rivers and deserts"},
            {"quartz", "quartz: mine nether_quartz_ore in the Nether"},
            {"emerald", "emeralds: trade with villagers, or mine emerald_ore in mountains"},
    };

    /** Advice on getting what a failed craft is missing: chests it remembers first, then the usual source. */
    static String sources(Bot b, ServerPlayer p, String msg) {
        String low = msg.toLowerCase(Locale.ROOT);
        int cut = low.indexOf("not enough materials");
        if (cut < 0) cut = low.indexOf("more materials");
        if (cut < 0) return "";
        String miss = low.substring(cut);
        List<String> tips = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String[] src : SOURCES) {
            if (!miss.contains(src[0]) || !seen.add(src[0])) continue;
            List<String> chests = b.chestsWith(p, src[0]);
            tips.add(chests.isEmpty() ? src[1] : src[0] + " is in your " + chests.get(0));
            if (tips.size() >= 3) break;
        }
        return tips.isEmpty() ? "" : ". Where to get it: " + String.join("; ", tips);
    }

    static final class Craft extends Action {
        private final net.minecraft.world.item.Item item;
        private final int count;
        /** The table it uses: it stays the same until the item is done or that table turns out not to serve. */
        private BlockPos table;
        /** The trip to it, null when not walking. */
        private PathSearch.Goal indo;
        /** Tables it could not get to use, and those left for later because the walk was long. */
        private final Set<Long> naoServe = new HashSet<>(), longe = new HashSet<>();
        private int andou;
        private boolean semPressa;
        /** Putting down its own table; semPropria: that did not work, or there is none. */
        private Posto.Colocar propria;
        private boolean semPropria, fezMesa;
        private boolean triedParts;
        private String tableNote = "", porque = "";
        private static final int PRESSA = 200;

        private int feitos;

        @Override
        public int unidades() {
            return feitos;
        }

        Craft(net.minecraft.world.item.Item item, int count) {
            super("craft");
            this.item = item;
            this.count = count;
        }

        private static boolean ehMesa(ServerPlayer p, BlockPos t) {
            return MESA.test(p.level().getBlockState(t));
        }

        /** The table it can use from here, its own choice first; null when there is none. */
        private BlockPos mesaAqui(ServerPlayer p) {
            if (table != null && ehMesa(p, table) && Posto.usa(p, table)) return table;
            for (BlockPos t : tables(p, 7, 16)) if (Posto.usa(p, t)) return t;
            return null;
        }

        private static boolean carrega(ServerPlayer p) {
            return Inv.find(p, s -> s.getItem() == Items.CRAFTING_TABLE) >= 0;
        }

        /** A table of its own to put down: the one it carries, or one made from planks or a log, like a player. */
        private boolean temMesa(ServerPlayer p) {
            if (carrega(p)) return true;
            return fezMesa = BotCompat.craft(p, Items.CRAFTING_TABLE, 1, false).made() > 0
                    || makeParts(p, Items.CRAFTING_TABLE, false, 2) && BotCompat.craft(p, Items.CRAFTING_TABLE, 1, false).made() > 0;
        }

        private void larga(Bot b, ServerPlayer p, Set<Long> em, String why) {
            em.add(table.asLong());
            porque = why;
            com.kxinha.claudecompanion.ClaudeCompanion.LOG.info("MESA_TROCADA em={} motivo=\"{}\" tarefa={}", fmt(table), why, taskId);
            table = null;
            indo = null;
            b.nav.stop(p);
        }

        /** Walks to the table. True when that is over: it can use it, or table is null and another one has to do. */
        private boolean anda(Bot b, ServerPlayer p) {
            if (Posto.usa(p, table)) {
                indo = null;
                b.nav.stop(p);
                return true;
            }
            if (!ehMesa(p, table)) {
                larga(b, p, naoServe, "the crafting table at " + fmt(table) + " is gone");
                return true;
            }
            if (!b.nav.indoPara(indo)) {
                b.nav.go(indo, true);
                b.nav.destinoFixo();
            }
            Nav.St st = b.nav.tick(p);
            if (Posto.usa(p, table)) return anda(b, p);
            if (st == Nav.St.FAILED) larga(b, p, naoServe, "could not reach the crafting table at " + fmt(table) + " (" + b.nav.error + ")");
            else if (st != Nav.St.WORKING) larga(b, p, naoServe, "cannot use the crafting table at " + fmt(table) + " from beside it");
            // A player who carries a table puts it down instead of walking on for long.
            else if (++andou > PRESSA && !semPressa && !semPropria && carrega(p)) larga(b, p, longe, "the crafting table at " + fmt(table) + " was too far to walk to");
            else return false;
            return true;
        }

        /**
         * With the materials in the bag it always ends with the item: a table it can use from here, another
         * one it can get to, the one it carries, a new one, and room made for it. Every step leaves one option less.
         */
        @Override
        void tick(Bot b, ServerPlayer p) {
            snapshot(p);
            if (propria != null) {
                if (!propria.tick(b, p)) return;
                if (propria.posto != null) {
                    table = propria.posto;
                    tableNote = (porque.isEmpty() ? "" : " " + Character.toUpperCase(porque.charAt(0)) + porque.substring(1) + ", so I used my own.")
                            + " Placed a crafting table" + (fezMesa ? " I made" : "") + " at " + fmt(table) + ".";
                } else {
                    semPropria = true;
                    porque = "could not place my crafting table (" + propria.erro + ")";
                }
                propria = null;
            } else if (indo != null && !anda(b, p)) return;
            BlockPos near = mesaAqui(p);
            boolean atTable = near != null;
            CraftResult r = BotCompat.craft(p, item, count, atTable);
            if (r.made() == 0 && (!r.needsTable() || atTable) && !triedParts) {
                triedParts = true;
                for (int round = 0; round < 3 && r.made() == 0; round++) {
                    if (!makeParts(p, item, atTable, 2)) break;
                    r = BotCompat.craft(p, item, count, atTable);
                }
            }
            if (r.made() > 0) {
                feitos = r.made();
                if (atTable) Body.lookAt(p, Vec3.atCenterOf(near));
                p.swing(InteractionHand.MAIN_HAND, true);
                ok(r.message() + "." + tableNote + gained(p));
                return;
            }
            if (!r.needsTable() || atTable) {
                fail(r.message() + sources(b, p, r.message()));
                return;
            }
            table = null;
            for (BlockPos t : tables(p, 24, 16)) if (!naoServe.contains(t.asLong()) && !longe.contains(t.asLong())) {
                table = t;
                indo = Posto.ate(new World(p.level()), t);
                return;
            }
            if (!semPropria) {
                if (temMesa(p)) {
                    propria = new Posto.Colocar(s -> s.getItem() == Items.CRAFTING_TABLE);
                    return;
                }
                semPropria = true;
                if (porque.isEmpty()) porque = "there is no crafting table within 24 blocks";
                porque += ", and I cannot make one (it takes 4 planks, one log is enough; I have " + Inv.count(p, s -> s.is(net.minecraft.tags.ItemTags.PLANKS)) + " planks)";
            }
            if (!longe.isEmpty()) {
                longe.clear();
                semPressa = true;
                return;
            }
            fail(r.message() + ": " + porque);
        }
    }

    /**
     * Crafts missing ingredients (planks, sticks, ingots from blocks...) for the recipe that lacks the fewest items.
     * Returns true when something was crafted.
     */
    static boolean makeParts(ServerPlayer p, net.minecraft.world.item.Item item, boolean table, int depth) {
        List<List<net.minecraft.world.item.crafting.Ingredient>> grids = BotCompat.recipeGrids(p, item, table);
        grids.sort(java.util.Comparator.comparingInt(g -> CraftPlan.missing(p, g).size()));
        for (List<net.minecraft.world.item.crafting.Ingredient> g : grids) {
            List<net.minecraft.world.item.crafting.Ingredient> miss = CraftPlan.missing(p, g);
            if (miss.isEmpty()) return false;
            java.util.Map<net.minecraft.world.item.crafting.Ingredient, Integer> need = new java.util.IdentityHashMap<>();
            for (var ing : miss) need.merge(ing, 1, Integer::sum);
            boolean any = false;
            for (var e : need.entrySet()) {
                ItemStack[] opts = com.kxinha.claudecompanion.Mc.options(e.getKey());
                boolean got = false;
                for (int i = 0; i < opts.length && i < 24 && !got; i++) {
                    net.minecraft.world.item.Item part = opts[i].getItem();
                    if (part == item) continue;
                    CraftResult cr = BotCompat.craft(p, part, e.getValue(), table);
                    if (cr.made() == 0 && depth > 1 && makeParts(p, part, table, depth - 1)) cr = BotCompat.craft(p, part, e.getValue(), table);
                    got = cr.made() > 0;
                }
                any |= got;
                if (!got) break;
            }
            if (any) return true;
        }
        return false;
    }

    static final class Smelt extends Action {
        private final Predicate<ItemStack> input;
        private final String what;
        private int want;
        private final Predicate<ItemStack> fuel;
        /** One batch of a plan: an empty furnace of its own, never one with something in it, and only with ore from the bag. */
        private boolean lote;
        private Posto.Colocar pondo;

        Smelt lote(boolean sim) {
            lote = sim;
            return this;
        }

        static boolean vazia(AbstractFurnaceBlockEntity f) {
            return f.getItem(0).isEmpty() && f.getItem(1).isEmpty() && f.getItem(2).isEmpty();
        }

        /**
         * May it put this in that furnace? regra: TaskQueue.regraForno. Always an empty one, or somebody's things would be
         * mixed with it; only the one the owner told it to use may have more of the same in it.
         */
        static boolean serve(ServerPlayer p, BlockPos c, ItemStack bruto, int regra) {
            if (!(p.level().getBlockEntity(c) instanceof AbstractFurnaceBlockEntity f) || !permitida(p, c, regra) || !BotCompat.canSmelt(p.level(), bruto, f)) return false;
            if (vazia(f)) return true;
            if (regra < 2) return false;
            ItemStack in = f.getItem(0), out = f.getItem(2);
            return (in.isEmpty() || ItemStack.isSameItem(in, bruto)) && (out.isEmpty() || ItemStack.isSameItem(out, BotCompat.smeltResult(p.level(), bruto)));
        }

        static boolean permitida(ServerPlayer p, BlockPos c, int regra) {
            return regra == 2 || Construcoes26.fornalhaDele(p.getUUID(), p.level(), c) || regra == 1 && !Construcoes26.fornalhaDeJogador(p.level(), c);
        }

        /** Still to come out of its furnace. */
        int falta() {
            return Math.max(0, want - got);
        }
        private BlockPos furnace;
        /** The walk to it, and the furnaces it could not get to. */
        private PathSearch.Goal indo;
        private final Set<Long> semCaminho = new HashSet<>();
        /** Where that furnace is: the same numbers in another dimension are another place. */
        private net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dim;
        private int phase;
        private int got;
        private boolean loaded;
        /** Items that were already in the output before this batch went in: collected, but not counted as progress. */
        private int jaNaSaida;

        @Override
        boolean watched() {
            return false;
        }

        @Override
        public int unidades() {
            return got;
        }

        /** The batch is in a lit furnace and nothing is ready yet: the bot may work nearby meanwhile. */
        boolean esperandoForno(ServerPlayer p) {
            AbstractFurnaceBlockEntity f = be(p);
            return phase == 3 && loaded && f != null && !f.getItem(0).isEmpty() && f.getItem(2).getCount() < Math.max(1, want - got) && acesa(p);
        }

        /** Burning now. Out of fuel or with its output blocked it goes out: nothing to wait for. */
        private boolean acesa(ServerPlayer p) {
            BlockState s = p.level().getBlockState(furnace);
            if (s.hasProperty(AbstractFurnaceBlock.LIT)) return s.getValue(AbstractFurnaceBlock.LIT);
            // A mod's furnace without that property: ask the block itself.
            AbstractFurnaceBlockEntity f = be(p);
            return f != null && f.saveWithoutMetadata(p.registryAccess()).getIntOr("lit_time_remaining", 0) > 0;
        }

        /** The bot is in the furnace's dimension. */
        boolean naDimensao(ServerPlayer p) {
            return dim == null || p.level().dimension() == dim;
        }

        net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimensao() {
            return dim;
        }

        /** What the furnace says about this batch (idle wait and panel). Null when it is gone or its chunk is not loaded. */
        com.kxinha.claudecompanion.idle.EsperaProcesso.Foto processo(ServerPlayer p) {
            AbstractFurnaceBlockEntity f = furnace != null && naDimensao(p) && p.level().isLoaded(furnace) ? be(p) : null;
            if (f == null) return null;
            var tag = f.saveWithoutMetadata(p.registryAccess());
            boolean alto = f instanceof net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
            boolean defuma = f instanceof net.minecraft.world.level.block.entity.SmokerBlockEntity;
            ItemStack fu = f.getItem(1);
            long fogo = fu.isEmpty() ? 0 : (long) fu.getCount() * fu.getBurnTime(null, p.level().fuelValues()) / (alto || defuma ? 2 : 1);
            return new com.kxinha.claudecompanion.idle.EsperaProcesso.Foto(alto ? "alto-forno" : defuma ? "defumador" : "fornalha",
                    got + Math.max(0, f.getItem(2).getCount() - jaNaSaida), want, f.getItem(0).getCount(),
                    tag.getIntOr("cooking_time_spent", 0), tag.getIntOr("cooking_total_time", 0), tag.getIntOr("lit_time_remaining", 0) + fogo);
        }

        /** Its batch went into a furnace. */
        boolean temLote() {
            return loaded && furnace != null;
        }

        /** Loaded already: it can be paused without leaving ore half handled. */
        boolean carregou() {
            return loaded && phase >= 3 || want == 0;
        }

        /** The batch is done (or the furnace is gone, or went out before the end): time to come back and collect. */
        boolean prontoParaColetar(ServerPlayer p) {
            AbstractFurnaceBlockEntity f = be(p);
            if (f == null) return true;
            int pronto = f.getItem(2).getCount() - jaNaSaida;
            return pronto >= want - got || f.getItem(0).isEmpty() || !acesa(p);
        }

        BlockPos fornalha() {
            return furnace;
        }

        Smelt(Predicate<ItemStack> input, String what, int want, Predicate<ItemStack> fuel) {
            super("smelt");
            this.input = input;
            this.what = what;
            this.want = want;
            this.fuel = fuel;
        }

        /** The world was closed with its batch in this furnace: go back to that one, never load a second batch. */
        Smelt retomar(BlockPos f, String dimensao) {
            furnace = f;
            dim = net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION, net.minecraft.resources.Identifier.parse(dimensao));
            loaded = true;
            phase = 1;
            return this;
        }

        private AbstractFurnaceBlockEntity be(ServerPlayer p) {
            return furnace != null && naDimensao(p) && p.level().getBlockEntity(furnace) instanceof AbstractFurnaceBlockEntity f ? f : null;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            snapshot(p);
            status = "got " + got + (want > 0 ? "/" + want : "");
            if (ticks > 20 * (60 + 12 * Math.max(want, 1))) {
                fail("smelting took too long, got " + got + "." + gained(p));
                return;
            }
            switch (phase) {
                case 0 -> {
                    if (pondo != null) {
                        if (!pondo.tick(b, p)) return;
                        furnace = pondo.posto;
                        String why = pondo.erro;
                        pondo = null;
                        if (furnace == null) {
                            fail("no furnace nearby that can smelt " + what + " and none to place (" + why + "). A furnace takes 8 cobblestone at a crafting table");
                            return;
                        }
                        dim = p.level().dimension();
                        phase = 1;
                        return;
                    }
                    ItemStack sample = ItemStack.EMPTY;
                    int slot = Inv.find(p, input);
                    if (want > 0) {
                        if (slot < 0 && lote) {
                            fail("I have no " + what + " to smelt");
                            return;
                        }
                        if (slot < 0) {
                            // Resuming (after a pause or a reload): the batch may already be in a furnace nearby.
                            for (BlockPos c : findBlocks(p, furnaces(), 24, 64, semCaminho)) {
                                if (Construcoes26.temLote(p.getUUID(), p.level(), c) && !b.tasks.ocupadas(taskId).contains(c.asLong()) && p.level().getBlockEntity(c) instanceof AbstractFurnaceBlockEntity f
                                        && (input.test(f.getItem(0)) || !f.getItem(2).isEmpty() && !f.getItem(0).isEmpty() && input.test(f.getItem(0))
                                        || f.getItem(0).isEmpty() && !f.getItem(2).isEmpty())) {
                                    furnace = c;
                                    dim = p.level().dimension();
                                    loaded = true;
                                    phase = 1;
                                    return;
                                }
                            }
                            fail("I have no " + what + " to smelt");
                            return;
                        }
                        sample = p.getInventory().getItem(slot);
                    }
                    BlockPos best = null;
                    Set<Long> deOutro = b.tasks.ocupadas(taskId);
                    int regra = lote ? 0 : b.tasks.regraForno(taskId);
                    for (BlockPos c : findBlocks(p, furnaces(), lote ? 16 : 24, 64, semCaminho)) {
                        if (deOutro.contains(c.asLong()) || !(p.level().getBlockEntity(c) instanceof AbstractFurnaceBlockEntity f)) continue;
                        if (want == 0 ? f.getItem(2).isEmpty() || !permitida(p, c, regra) : !serve(p, c, sample, regra)) continue;
                        if (regra < 2 && b.viver.barrado(p, c) != null) continue;
                        best = c;
                        break;
                    }
                    if (best == null) {
                        if (want == 0) {
                            ok("no furnace nearby has anything to collect");
                            return;
                        }
                        pondo = new Posto.Colocar(s -> Inv.id(s.getItem()).equals("minecraft:furnace")); // makes room when there is none
                        return;
                    }
                    furnace = best;
                    dim = p.level().dimension();
                    phase = 1;
                }
                case 1 -> {
                    if (Posto.usa(p, furnace)) {
                        b.nav.stop(p);
                        indo = null;
                        phase = 2;
                        return;
                    }
                    if (indo == null || !b.nav.indoPara(indo)) {
                        b.nav.go(indo = Posto.ate(new World(p.level()), furnace), true);
                        b.nav.destinoFixo();
                    }
                    Nav.St st = b.nav.tick(p);
                    if (st == Nav.St.WORKING || Posto.usa(p, furnace)) return;
                    b.nav.stop(p);
                    indo = null;
                    if (loaded) fail("could not reach the furnace (" + b.nav.error + ")");
                    else {
                        // Nothing in it yet: another one will do.
                        semCaminho.add(furnace.asLong());
                        phase = 0;
                    }
                }
                case 2 -> {
                    AbstractFurnaceBlockEntity f = be(p);
                    if (f == null) {
                        phase = 0;
                        return;
                    }
                    if (!Posto.usa(p, furnace)) { // a reflex took it away, maybe behind a wall
                        phase = 1;
                        return;
                    }
                    int cru = want > 0 ? Inv.find(p, input) : -1;
                    if (!loaded && cru >= 0 && !serve(p, furnace, p.getInventory().getItem(cru), lote ? 0 : b.tasks.regraForno(taskId))) {
                        semCaminho.add(furnace.asLong()); // somebody used it meanwhile
                        phase = 0;
                        return;
                    }
                    Body.lookAt(p, Vec3.atCenterOf(furnace));
                    if (!loaded && want > 0) {
                        loaded = true;
                        jaNaSaida = f.getItem(2).getCount();
                        load(p, f);
                        Construcoes26.lote(p.getUUID(), p.level(), furnace, true);
                        if (lote) want = Math.max(1, f.getItem(0).getCount());
                        b.tasks.carregou(taskId, this);
                    }
                    phase = 3;
                }
                case 3 -> {
                    AbstractFurnaceBlockEntity f = be(p);
                    if (f == null) {
                        fail("the furnace is gone");
                        return;
                    }
                    if (!Posto.usa(p, furnace)) {
                        phase = 1;
                        return;
                    }
                    ItemStack out = f.getItem(2);
                    if (!out.isEmpty()) {
                        ItemStack taken = f.removeItem(2, out.getCount());
                        taken.onCraftedBy(p, taken.getCount());
                        int skip = Math.min(taken.getCount(), jaNaSaida);
                        jaNaSaida -= skip;
                        got += taken.getCount() - skip;
                        Inv.give(p, taken);
                        f.awardUsedRecipesAndPopExperience(p);
                        f.setChanged();
                    }
                    boolean inputLeft = !f.getItem(0).isEmpty();
                    if (want > 0 && got >= want || !inputLeft && f.getItem(2).isEmpty()) {
                        Construcoes26.lote(p.getUUID(), p.level(), furnace, false);
                        ok("smelted and collected " + got + "." + gained(p));
                        return;
                    }
                    BlockState s = p.level().getBlockState(furnace);
                    boolean lit = s.hasProperty(AbstractFurnaceBlock.LIT) && s.getValue(AbstractFurnaceBlock.LIT);
                    if (inputLeft && !lit && f.getItem(1).isEmpty() && ticks > 40) {
                        // Nothing is left behind: what is not cooked comes along, and the task goes on with other fuel.
                        int volta = Math.min(f.getItem(0).getCount(), lote ? 64 : Math.max(0, want - got));
                        if (want > 0 && volta > 0) {
                            Inv.give(p, f.removeItem(0, volta));
                            f.setChanged();
                        }
                        if (f.getItem(0).isEmpty() && f.getItem(2).isEmpty()) Construcoes26.lote(p.getUUID(), p.level(), furnace, false);
                        fail("the furnace ran out of fuel, collected " + got + " so far." + gained(p));
                    }
                }
                default -> phase = 0;
            }
        }

        private void load(ServerPlayer p, AbstractFurnaceBlockEntity f) {
            ItemStack in = f.getItem(0);
            int room = in.isEmpty() ? 64 : in.getMaxStackSize() - in.getCount();
            int n = Math.min(Math.min(want, room), Inv.count(p, input));
            List<ItemStack> parts = Inv.take(p, input, n);
            for (ItemStack s : parts) {
                ItemStack cur = f.getItem(0);
                if (cur.isEmpty()) f.setItem(0, s);
                else {
                    cur.grow(s.getCount());
                }
            }
            int toCook = f.getItem(0).getCount();
            var fuels = p.level().fuelValues();
            ItemStack curFuel = f.getItem(1);
            int have = curFuel.isEmpty() ? 0 : curFuel.getCount() * curFuel.getBurnTime(null, fuels) / 200;
            int needSmelts = toCook - have;
            if (needSmelts <= 0) return;
            int best = -1;
            int bestBurn = 0;
            for (int i = 0; i < 36; i++) {
                ItemStack s = p.getInventory().getItem(i);
                if (s.isEmpty() || input.test(s)) continue;
                if (fuel != null ? !fuel.test(s) : s.getBurnTime(null, fuels) <= 0) continue;
                if (!curFuel.isEmpty() && !ItemStack.isSameItem(curFuel, s)) continue;
                int burn = s.getBurnTime(null, fuels);
                if (burn <= 0) burn = 1600;
                String id = Inv.id(s.getItem());
                if (id.contains("lava_bucket") || id.contains("sapling")) burn = Math.min(burn, 100);
                if (burn > bestBurn) {
                    bestBurn = burn;
                    best = i;
                }
            }
            if (best < 0) return;
            ItemStack fuelStack = p.getInventory().getItem(best);
            int items = (int) Math.ceil(needSmelts * 200.0 / Math.max(bestBurn, 1));
            ItemStack put = fuelStack.split(Math.min(items, fuelStack.getCount()));
            if (curFuel.isEmpty()) f.setItem(1, put);
            else curFuel.grow(put.getCount());
            f.setChanged();
        }
    }

    // Entities

    static boolean attackable(Bot b, LivingEntity e, ServerPlayer self) {
        if (e == self || !e.isAlive() || e instanceof Player) return false;
        if (e instanceof TamableAnimal t && t.isTame()) return false;
        return !BotManager.isBot(e.getUUID());
    }

    /** Animals a player hunts for meat. */
    static final Set<String> FOOD_ANIMALS = Set.of("cow", "pig", "sheep", "chicken", "rabbit", "mooshroom");

    /** Words that mean "any animal that gives meat", so the bot takes the chicken next to it instead of looking for a cow. */
    static boolean foodWord(String q) {
        String f = q == null ? "" : q.trim().toLowerCase(Locale.ROOT).replace(' ', '_').replace("minecraft:", "");
        return Set.of("food", "meat", "animal", "animals", "#animals", "#minecraft:animals", "food_animal", "food_animals", "livestock", "any_animal")
                .contains(f);
    }

    /** A grown food animal nobody named (named ones are someone's pets). */
    static boolean foodAnimal(Entity e) {
        return e instanceof net.minecraft.world.entity.animal.Animal a && a.isAlive() && !a.isBaby() && !a.hasCustomName()
                && FOOD_ANIMALS.contains(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath());
    }

    /** Food animals around, "3 chicken (nearest 6 blocks), 1 cow (20 blocks)", or empty. */
    static String foodAnimalsNear(ServerPlayer p, double radius) {
        java.util.Map<String, Integer> n = new java.util.TreeMap<>();
        java.util.Map<String, Double> near = new java.util.HashMap<>();
        for (Entity e : p.level().getEntities(p, p.getBoundingBox().inflate(radius), Actions::foodAnimal)) {
            String k = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
            n.merge(k, 1, Integer::sum);
            near.merge(k, (double) e.distanceTo(p), Math::min);
        }
        List<String> l = new ArrayList<>();
        n.entrySet().stream().sorted(java.util.Comparator.comparingDouble(e -> near.get(e.getKey())))
                .forEach(e -> l.add(String.format(Locale.ROOT, "%d %s (%s%.0f blocks)", e.getValue(), e.getKey(), e.getValue() > 1 ? "nearest " : "", near.get(e.getKey()))));
        return String.join(", ", l);
    }

    static Predicate<Entity> entityFilter(String q) {
        String f = q == null ? "" : q.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        if (foodWord(f)) return Actions::foodAnimal;
        return e -> {
            if (f.isEmpty() || f.equals("hostile") && e instanceof net.minecraft.world.entity.monster.Enemy) return true;
            String id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
            return id.equals(f) || id.endsWith(":" + f) || id.contains(f) || e.getName().getString().toLowerCase(Locale.ROOT).contains(f);
        };
    }

    static final class Attack extends Action {
        static final int RADIUS = 64;
        private final Predicate<Entity> filter;
        private final String what;
        private final int want;
        private final Set<UUID> skip = new HashSet<>();
        private final Fight.Chase chase = new Fight.Chase();
        private UUID target;
        private int kills;
        private int unreachable;
        private int targetTicks;
        private String lastWhy = "";
        /** Where the last kill dropped its loot, picked up before moving on. */
        private Vec3 lootAt;
        private int lootTicks;
        private UUID chasingItem;

        Attack(Predicate<Entity> filter, String what, int want, UUID first) {
            super("attack");
            this.filter = filter;
            this.what = what;
            this.want = want;
            this.target = first;
        }

        /** The defend reflex may step in against something attacking it meanwhile, and it eats when hungry. */
        @Override
        boolean interruptible() {
            return true;
        }

        @Override
        public int unidades() {
            return kills;
        }

        private String weaponText(ServerPlayer p) {
            String w = Fight.weaponName(p);
            String bow = chase.shots > 0 ? " Shot " + chase.shots + " arrows." : "";
            if (w == null && chase.hits == 0 && chase.shots > 0) return bow;
            return (w != null ? " Fought with " + w + "." : " Fought bare handed, a sword or axe kills several times faster.") + bow;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            snapshot(p);
            status = kills + "/" + want + " " + what;
            Entity cur = entity(p, target);
            if (cur instanceof LivingEntity le && !le.isAlive()) {
                kills++;
                lootAt = le.position();
                lootTicks = 0;
                target = null;
                cur = null;
            }
            if (lootAt != null && pickUpLoot(b, p)) return;
            if (cur == null || cur.level() != p.level()) {
                target = null;
                if (kills >= want) {
                    ok("killed " + kills + " " + what + "." + weaponText(p) + gained(p));
                    return;
                }
                LivingEntity best = null;
                for (LivingEntity e : p.level().getEntitiesOfClass(LivingEntity.class, p.getBoundingBox().inflate(RADIUS),
                        e -> attackable(b, e, p) && filter.test(e) && !skip.contains(e.getUUID()))) {
                    if (best == null || e.distanceTo(p) < best.distanceTo(p)) best = e;
                }
                if (best == null) {
                    String unreach = unreachable > 0 ? " (" + unreachable + " I saw were out of reach" + (lastWhy.isEmpty() ? "" : ", " + lastWhy) + ")" : "";
                    // Hunting one kind with another food animal right here: say so, a player would take that one.
                    String other = FOOD_ANIMALS.contains(what.toLowerCase(Locale.ROOT).replace("minecraft:", "")) ? foodAnimalsNear(p, RADIUS) : "";
                    String alt = other.isEmpty() ? "" : " But there are " + other + " here: attack food takes the nearest of them.";
                    if (kills > 0) ok("killed " + kills + " " + what + ", no more within " + RADIUS + " blocks" + unreach + "." + alt + weaponText(p) + gained(p));
                    else fail("no " + what + " within " + RADIUS + " blocks of " + here(p) + unreach + "." + (alt.isEmpty() ? " Next, explore with looking_for " + what
                            + " to search farther (animals live on grass, monsters come out at night and in caves)" : alt));
                    return;
                }
                target = best.getUUID();
                cur = best;
                chase.reset();
                targetTicks = 0;
            }
            LivingEntity t = (LivingEntity) cur;
            if (p.distanceTo(t) > RADIUS + 16 || ++targetTicks > 20 * 60) {
                giveUp(b, p, t, p.distanceTo(t) > RADIUS + 16 ? "one got away" : "one took too long");
                return;
            }
            // The AI asking for a fight does not make it a good one.
            if (targetTicks % 20 == 1) {
                String nao = b.viver.recusa(p, t, taskId);
                if (nao != null) {
                    fail(nao + (kills > 0 ? ". Killed " + kills + " before" : "") + gained(p));
                    return;
                }
            }
            if (!Fight.tick(b, p, t, chase, true)) giveUp(b, p, t, b.nav.error);
        }

        /** True while there is loot left to walk to, for a few seconds at most. */
        private boolean pickUpLoot(Bot b, ServerPlayer p) {
            if (++lootTicks > 120 || Inv.freeSlots(p) == 0) {
                lootAt = null;
                return false;
            }
            Vec3 at = lootAt;
            ItemEntity best = null;
            for (ItemEntity e : p.level().getEntitiesOfClass(ItemEntity.class, new AABB(at, at).inflate(6), e -> e.isAlive())) {
                if (best == null || e.distanceTo(p) < best.distanceTo(p)) best = e;
            }
            if (best == null) {
                // Loot appears on the death tick, but give it a moment in case it is still flying.
                if (lootTicks > 5) lootAt = null;
                return lootAt != null;
            }
            if (!best.getUUID().equals(chasingItem) || b.nav.state() != Nav.St.WORKING) {
                b.nav.pegar(p, best, false);
                chasingItem = best.getUUID();
            }
            if (b.nav.tick(p) == Nav.St.FAILED) {
                lootAt = null;
                return false;
            }
            return true;
        }

        private void giveUp(Bot b, ServerPlayer p, LivingEntity t, String why) {
            skip.add(t.getUUID());
            unreachable++;
            lastWhy = why == null ? "" : why;
            target = null;
            b.nav.stop(p);
        }
    }

    /** Walks in a direction leg by leg, notes what it sees, and stops early when it finds what it looks for. */
    static final class Explore extends Action {
        private final double dirX, dirZ;
        private final String dirName;
        private final int distance;
        private final String lookingFor;
        private final Predicate<BlockState> blocks;
        private final Predicate<Entity> entities;
        private Vec3 start;
        private boolean walking;
        private Vec3 legStart;
        private int legFails;
        private double turn;
        private final Set<String> biomes = new java.util.LinkedHashSet<>();
        private final java.util.Map<String, Integer> seen = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, BlockPos> spotted = new java.util.LinkedHashMap<>();

        Explore(double dirX, double dirZ, String dirName, int distance, String lookingFor, Predicate<BlockState> blocks, Predicate<Entity> entities) {
            super("explore");
            double l = Math.hypot(dirX, dirZ);
            this.dirX = dirX / l;
            this.dirZ = dirZ / l;
            this.dirName = dirName;
            this.distance = distance;
            this.lookingFor = lookingFor;
            this.blocks = blocks;
            this.entities = entities;
        }

        /** The farthest it got, and when: shut in, it would go back and forth for ever, each leg "arriving". */
        private double maisLonge;
        private int avancouEm;
        private static final int PARADO = 600, AVANCO = 8;

        /** Big buildings show from far away: scan up to 96 blocks around, sampled, not just 24. */
        private boolean far;

        Explore far() {
            far = true;
            return this;
        }

        /** Looking for a plan: what lies where it has just died is not found, or it would stop there again and again. */
        private boolean serve(Bot b, ServerPlayer p, BlockPos c) {
            return !b.viver.barraAlgo(p) || !b.tasks.passoDePlano(taskId) || b.viver.barrado(p, c) == null;
        }

        private BlockPos farFind(Bot b, ServerPlayer p) {
            ServerLevel lvl = p.level();
            BlockPos c = p.blockPosition();
            BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
            BlockPos best = null;
            double bd = Double.MAX_VALUE;
            int y0 = Math.max(lvl.getMinY(), c.getY() - 48), y1 = Math.min((lvl.getMaxY() + 1) - 1, c.getY() + 48);
            for (int x = -96; x <= 96; x += 3) {
                for (int z = -96; z <= 96; z += 3) {
                    if (x * x + z * z > 96 * 96) continue;
                    int cx = (c.getX() + x) >> 4, cz = (c.getZ() + z) >> 4;
                    if (!lvl.hasChunk(cx, cz)) continue;
                    for (int y = y0; y <= y1; y += 2) {
                        m.set(c.getX() + x, y, c.getZ() + z);
                        if (!blocks.test(lvl.getBlockState(m)) || !serve(b, p, m)) continue;
                        double d = m.distSqr(c);
                        if (d < bd) {
                            bd = d;
                            best = m.immutable();
                        }
                        break;
                    }
                }
            }
            return best;
        }

        private String summary() {
            StringBuilder sb = new StringBuilder();
            if (!biomes.isEmpty()) sb.append(" Biomes ").append(String.join(", ", biomes)).append('.');
            if (!seen.isEmpty()) {
                sb.append(" Saw ");
                int n = 0;
                for (var e : seen.entrySet()) {
                    if (n++ >= 12) break;
                    sb.append(n > 1 ? ", " : "").append(e.getKey()).append(e.getValue() > 1 ? " x" + e.getValue() : "");
                }
                sb.append('.');
            }
            if (!spotted.isEmpty()) {
                sb.append(" In view ");
                int n = 0;
                for (var e : spotted.entrySet()) sb.append(n++ > 0 ? ", " : "").append(e.getKey()).append(" at ").append(fmt(e.getValue()));
                sb.append('.');
            }
            return sb.toString();
        }

        private static final java.util.Map<net.minecraft.world.level.block.Block, Boolean> NOTABLE = new java.util.concurrent.ConcurrentHashMap<>();

        /** Ores, chests and spawners are worth a note. */
        private static boolean notable(BlockState s) {
            return NOTABLE.computeIfAbsent(s.getBlock(), bl -> {
                String id = Inv.id(bl);
                return id.endsWith("_ore") || id.endsWith("chest") || id.endsWith("spawner");
            });
        }

        private void look(ServerPlayer p) {
            ServerLevel lvl = p.level();
            lvl.getBiome(p.blockPosition()).unwrapKey().ifPresent(k -> biomes.add(k.identifier().getPath()));
            java.util.Map<String, Integer> now = new java.util.HashMap<>();
            for (Entity e : lvl.getEntities(p, p.getBoundingBox().inflate(24), e -> e instanceof LivingEntity && e.isAlive() && !(e instanceof Player))) {
                now.merge(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath(), 1, Integer::sum);
            }
            now.forEach((k, v) -> seen.merge(k, v, Math::max));
            // Ores and the like in cave walls, where a player would spot them. The first of each kind is kept.
            World w = new World(lvl);
            for (BlockPos bp : findBlocks(p, Explore::notable, 16, 30, null)) {
                if (spotted.size() >= 12) break;
                if (!w.exposed(bp.getX(), bp.getY(), bp.getZ())) continue;
                spotted.putIfAbsent(Inv.id(lvl.getBlockState(bp).getBlock()).replace("minecraft:", ""), bp);
            }
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            if (start == null) start = p.position();
            double went = Math.hypot(p.getX() - start.x, p.getZ() - start.z);
            status = String.format(Locale.ROOT, "%.0f/%d blocks %s%s", went, distance, dirName, lookingFor == null ? "" : ", looking for " + lookingFor);
            if (ticks % 20 == 1 && lookingFor != null) {
                Entity foundE = null;
                if (entities != null) {
                    for (Entity e : p.level().getEntities(p, p.getBoundingBox().inflate(48), e -> e.isAlive() && entities.test(e))) {
                        if (foundE == null || e.distanceTo(p) < foundE.distanceTo(p)) foundE = e;
                    }
                }
                if (foundE != null) {
                    ok(String.format(Locale.ROOT, "found %s at %s, %.0f blocks from me, after %.0f blocks %s. I am at %s.%s",
                            foundE.getName().getString(), fmt(foundE.blockPosition()), foundE.distanceTo(p), went, dirName, here(p), summary()));
                    return;
                }
                if (blocks != null) {
                    List<BlockPos> l = far && ticks % 60 == 1 ? java.util.Optional.ofNullable(farFind(b, p)).map(List::of).orElse(List.of())
                            : findBlocks(p, blocks, 24, b.viver.barraAlgo(p) ? 400 : 1, null).stream().filter(c -> serve(b, p, c)).limit(1).toList();
                    // Wood is a tree, not the post of a house: the same question as everywhere else.
                    if (!l.isEmpty() && (!"#minecraft:logs".equals(lookingFor) || Arvores.madeira(p, 24, c -> serve(b, p, c)))) {
                        BlockPos f = l.get(0);
                        ok(String.format(Locale.ROOT, "found %s at %s, %.0f blocks from me, after %.0f blocks %s. I am at %s.%s",
                                Inv.id(p.level().getBlockState(f).getBlock()), fmt(f), Math.sqrt(f.distSqr(p.blockPosition())), went, dirName, here(p), summary()));
                        return;
                    }
                }
            }
            if (ticks % 40 == 1) look(p);
            if (went >= distance) {
                ok(String.format(Locale.ROOT, "explored %.0f blocks %s, now at %s.%s%s", went, dirName, here(p),
                        lookingFor == null ? "" : " Did not find " + lookingFor + ", try another direction or go farther.", summary()));
                return;
            }
            if (went >= maisLonge + AVANCO) {
                maisLonge = went;
                avancouEm = ticks;
            } else if (ticks - avancouEm > PARADO) {
                b.nav.stop(p);
                fail(String.format(Locale.ROOT, "the way %s is blocked (got no farther than %.0f blocks for %d s), now at %s. Try another direction.%s", dirName, maisLonge, PARADO / 20, here(p), summary()));
                return;
            }
            if (!walking || b.nav.state() != Nav.St.WORKING) {
                double ang = Math.atan2(dirZ, dirX) + turn;
                // Legs are never shorter than the arrival radius, or the last one would end without a step.
                double step = Math.max(10, Math.min(32, distance - went + 6));
                b.nav.go(PathSearch.nearXZ(p.getX() + Math.cos(ang) * step, p.getZ() + Math.sin(ang) * step, 2.5), true);
                legStart = p.position();
                walking = true;
            }
            Nav.St st = b.nav.tick(p);
            if (st == Nav.St.ARRIVED && legStart.distanceTo(p.position()) < 2) st = Nav.St.FAILED;
            if (st == Nav.St.ARRIVED) {
                walking = false;
                legFails = 0;
                turn *= 0.5;
            } else if (st == Nav.St.FAILED) {
                walking = false;
                legFails++;
                turn = (legFails % 2 == 1 ? 1 : -1) * Math.PI / 4 * ((legFails + 1) / 2);
                if (legFails > 6) {
                    fail(String.format(Locale.ROOT, "the way %s is blocked (%s), explored %.0f blocks, now at %s. Try another direction.%s",
                            dirName, b.nav.error, went, here(p), summary()));
                }
            }
        }
    }

    /** Places many blocks of one kind in a box: filled, hollow, walls, floor or roof. Bottom layer first. */
    static final class Build extends Action {
        static final int MAX = 512;
        private final Predicate<ItemStack> item;
        private final String what;
        private final List<BlockPos> todo;
        private final Set<Long> pending = new HashSet<>();
        private final java.util.Map<Long, Integer> tries = new java.util.HashMap<>();
        private final int total;
        private int placed;
        private int occupied;
        private int failedSpots;
        private BlockPos target;
        private int cooldown;
        private int navFails;
        private String lastErr = "";
        /** Compass direction per spot for stairs, null for plain blocks. */
        private java.util.Map<Long, Direction> facing;
        private boolean upright;

        Build(Predicate<ItemStack> item, String what, List<BlockPos> spots) {
            super("build");
            this.item = item;
            this.what = what;
            this.todo = new ArrayList<>(spots);
            this.total = spots.size();
            for (BlockPos b : spots) pending.add(b.asLong());
        }

        Build facing(java.util.Map<Long, Direction> f) {
            facing = f;
            return this;
        }

        /** Logs and pillars stand up instead of lying on their side. */
        Build upright() {
            upright = true;
            return this;
        }

        static List<BlockPos> shape(BlockPos a, BlockPos b, String mode) {
            int x1 = Math.min(a.getX(), b.getX()), x2 = Math.max(a.getX(), b.getX());
            int y1 = Math.min(a.getY(), b.getY()), y2 = Math.max(a.getY(), b.getY());
            int z1 = Math.min(a.getZ(), b.getZ()), z2 = Math.max(a.getZ(), b.getZ());
            List<BlockPos> out = new ArrayList<>();
            for (int y = y1; y <= y2; y++) {
                for (int x = x1; x <= x2; x++) {
                    for (int z = z1; z <= z2; z++) {
                        boolean side = x == x1 || x == x2 || z == z1 || z == z2;
                        boolean keep = switch (mode) {
                            case "hollow" -> side || y == y1 || y == y2;
                            case "walls" -> side;
                            case "floor" -> y == y1;
                            case "roof" -> y == y2;
                            default -> true;
                        };
                        if (keep) {
                            out.add(new BlockPos(x, y, z));
                            if (out.size() > MAX) return out;
                        }
                    }
                }
            }
            return out;
        }

        private static boolean supported(ServerLevel lvl, BlockPos pos) {
            for (Direction d : Direction.values()) {
                BlockPos n = pos.relative(d);
                BlockState s = lvl.getBlockState(n);
                if (!s.canBeReplaced() && !s.getCollisionShape(lvl, n).isEmpty()) return true;
            }
            return false;
        }

        private boolean overlapsPending(int x, int y, int z) {
            return pending.contains(BlockPos.asLong(x, y, z)) || pending.contains(BlockPos.asLong(x, y + 1, z));
        }

        private void drop(BlockPos b) {
            todo.remove(b);
            pending.remove(b.asLong());
            if (b.equals(target)) target = null;
        }

        private String report(ServerPlayer p) {
            StringBuilder sb = new StringBuilder("placed " + placed + " of " + total + " " + what);
            if (occupied > 0) sb.append(", ").append(occupied).append(" spots already had other blocks (left alone)");
            if (failedSpots > 0) sb.append(", ").append(failedSpots).append(" spots failed (").append(lastErr).append(')');
            if (!todo.isEmpty()) sb.append(", ").append(todo.size()).append(" left");
            return sb.append(". Now at ").append(here(p)).append('.').append(gained(p)).toString();
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            snapshot(p);
            status = placed + "/" + total + " " + what;
            if (cooldown > 0) {
                cooldown--;
                return;
            }
            ServerLevel lvl = p.level();
            if (target == null) {
                // Skip what is already done or taken, then the lowest supported spot, nearest first.
                BlockPos best = null;
                double bestScore = Double.MAX_VALUE;
                for (BlockPos c : new ArrayList<>(todo)) {
                    BlockState s = lvl.getBlockState(c);
                    if (!s.canBeReplaced()) {
                        if (!item.test(new ItemStack(s.getBlock().asItem()))) occupied++;
                        drop(c);
                        continue;
                    }
                    if (!supported(lvl, c)) continue;
                    double score = c.getY() * 1000.0 + Math.sqrt(c.distToCenterSqr(p.getX(), p.getEyeY(), p.getZ()));
                    if (score < bestScore) {
                        bestScore = score;
                        best = c;
                    }
                }
                if (todo.isEmpty()) {
                    ok(report(p));
                    return;
                }
                if (best == null) {
                    fail(report(p) + " The rest has nothing next to it to place against, build up to it first");
                    return;
                }
                target = best;
                navFails = 0;
            }
            if (Inv.find(p, item) < 0) {
                fail("ran out of " + what + ", " + report(p));
                return;
            }
            BlockPos t = target;
            boolean inside = p.getBoundingBox().intersects(new AABB(t));
            if (Body.eyeDist(p, t) > 4.5 || inside) {
                if (b.nav.state() != Nav.St.WORKING) {
                    PathSearch.Goal near = PathSearch.reach(new World(lvl), t, 4.2);
                    b.nav.go(new PathSearch.Goal() {
                        @Override public boolean reached(int x, int y, int z) {
                            return !overlapsPending(x, y, z) && near.reached(x, y, z);
                        }

                        @Override public double h(int x, int y, int z) {
                            return near.h(x, y, z);
                        }
                    }, true);
                }
                Nav.St st = b.nav.tick(p);
                if (st == Nav.St.FAILED) {
                    lastErr = "could not get close, " + b.nav.error;
                    failedSpots++;
                    drop(t);
                    if (++navFails > 8) fail(report(p) + " Could not reach the rest");
                }
                if (st != Nav.St.ARRIVED) return;
                b.nav.stop(p);
            }
            Inv.hold(p, item);
            String err = Body.place(p, t, facing == null ? null : facing.get(t.asLong()), upright);
            if (err == null) {
                placed++;
                drop(t);
                cooldown = 3;
                return;
            }
            lastErr = err;
            int n = tries.merge(t.asLong(), 1, Integer::sum);
            target = null;
            cooldown = 5;
            if (n >= 3) {
                failedSpots++;
                drop(t);
            }
        }
    }

    static final class UseEntity extends Action {
        private final Predicate<Entity> filter;
        private final String what;
        private final Predicate<ItemStack> item;
        private UUID target;

        UseEntity(Predicate<Entity> filter, String what, Predicate<ItemStack> item) {
            super("use_entity");
            this.filter = filter;
            this.what = what;
            this.item = item;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            Entity t = entity(p, target);
            if (t == null) {
                Entity best = null;
                for (Entity e : p.level().getEntities(p, p.getBoundingBox().inflate(16), e -> e.isAlive() && filter.test(e))) {
                    if (best == null || e.distanceTo(p) < best.distanceTo(p)) best = e;
                }
                if (best == null) {
                    fail("no " + what + " within 16 blocks. go_to it first, or explore with looking_for " + what + " to search farther");
                    return;
                }
                target = best.getUUID();
                t = best;
            }
            if (p.distanceTo(t) > 2.8) {
                if (b.nav.state() != Nav.St.WORKING) b.nav.go(PathSearch.near(t.getX(), t.getY(), t.getZ(), 1.8), true);
                Nav.St st = b.nav.tick(p);
                if (st == Nav.St.FAILED) fail("could not reach it (" + b.nav.error + ")");
                if (ticks > 20 * 40) fail("could not reach it in time");
                return;
            }
            b.nav.stop(p);
            if (item != null && !Inv.hold(p, item)) {
                fail("I do not have that item");
                return;
            }
            Body.lookAt(p, t);
            InteractionResult r = p.interactOn(t, InteractionHand.MAIN_HAND, new Vec3(0, t.getBbHeight() * 0.5, 0));
            p.swing(InteractionHand.MAIN_HAND, true);
            ok("used " + (p.getMainHandItem().isEmpty() ? "my hand" : Inv.id(p.getMainHandItem().getItem())) + " on " + t.getName().getString() + " (" + com.kxinha.claudecompanion.Mc.describe(r) + ")");
        }
    }

    static Direction horizontal(Direction d) {
        return d.getAxis().isHorizontal() ? d : Direction.NORTH;
    }
}
