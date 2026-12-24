package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import com.kxinha.claudecompanion.ClaudeCompanion;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

/**
 * Chests the owner freed: the only ones a plan takes material from. Only his order frees one, not who put it
 * there; both halves of a double chest must be free, so one that a new half joined is closed again. Server thread.
 */
final class Bau {
    private Bau() {}

    static final int LONGE = 48;

    private static boolean bau(BlockState s) {
        return s.getBlock() instanceof ChestBlock || s.getBlock() instanceof BarrelBlock;
    }

    /** The chest, and its other half when it has one. */
    private static List<BlockPos> metades(ServerLevel l, BlockPos c) {
        BlockState s = l.getBlockState(c);
        List<BlockPos> r = new ArrayList<>(List.of(c.immutable()));
        if (s.getBlock() instanceof ChestBlock && s.getValue(ChestBlock.TYPE) != ChestType.SINGLE) r.add(c.relative(ChestBlock.getConnectedDirection(s)));
        return r;
    }

    static boolean livre(Bot b, ServerLevel l, BlockPos c) {
        return l.isLoaded(c) && bau(l.getBlockState(c)) && metades(l, c).stream().allMatch(q -> Construcoes26.bauLivre(b.rec.owner, l, q));
    }

    /** The owner's word, and only his. What was done, for him to read. */
    static String mudar(Bot b, ServerLevel l, BlockPos c, boolean liberar) {
        if (!l.isLoaded(c) || !bau(l.getBlockState(c))) return "Não há baú em " + Actions.fmt(c) + ".";
        for (BlockPos q : metades(l, c)) Construcoes26.liberarBau(b.rec.owner, l, q, liberar);
        ClaudeCompanion.LOG.info("BAU_{} em={} bot={}", liberar ? "LIBERADO" : "FECHADO", Actions.fmt(c), b.name());
        return liberar ? "Baú em " + Actions.fmt(c) + " liberado: " + b.name() + " pode pegar material dele, e quem você permitiu pode pedir coisas dele." : "Baú em " + Actions.fmt(c) + " fechado: " + b.name() + " não pega mais nada dele.";
    }

    static String comando(Bot b, ServerPlayer dono, String oque) {
        ServerLevel l = dono.level();
        if (oque.equals("lista")) {
            List<BlockPos> r = new ArrayList<>();
            for (BlockPos c : livres(b, l)) {
                // Loaded: only what is still free, and a double chest once. Far away: as it was marked.
                if (l.isLoaded(c) && (!livre(b, l, c) || metades(l, c).stream().anyMatch(r::contains))) continue;
                r.add(c);
            }
            return r.isEmpty() ? "Nenhum baú liberado nesta dimensão." : "Baús liberados: " + String.join(", ", r.stream().map(Actions::fmt).toList()) + ".";
        }
        if (!oque.equals("liberar") && !oque.equals("fechar")) return "Olhe para o baú e use /claude bau liberar ou /claude bau fechar. /claude bau lista mostra os liberados.";
        if (!(dono.pick(6, 0, false) instanceof net.minecraft.world.phys.BlockHitResult h) || !bau(l.getBlockState(h.getBlockPos()))) return "Olhe para o baú, de perto, e repita.";
        return mudar(b, l, h.getBlockPos(), oque.equals("liberar"));
    }

    private static List<BlockPos> livres(Bot b, ServerLevel l) {
        return Construcoes26.bausLivres(b.rec.owner, l).stream().map(BlockPos::of).toList();
    }

    /** Plain material only: nothing enchanted, named, or with things inside. */
    static boolean simples(ItemStack s) {
        return !s.isEmpty() && !s.isEnchanted() && !s.has(DataComponents.CUSTOM_NAME) && !s.has(DataComponents.CONTAINER) && !s.has(DataComponents.BUNDLE_CONTENTS)
                && !s.has(DataComponents.STORED_ENCHANTMENTS);
    }

    /** One free chest with some of these: where, of what (the kind there is most of), how many. */
    record Achado(BlockPos onde, String item, int tem) {}

    static Achado achar(Bot b, ServerPlayer p, List<String> ids, Predicate<BlockPos> olhar) {
        ServerLevel l = p.level();
        Achado melhor = null;
        double d = LONGE * LONGE;
        for (BlockPos c : livres(b, l)) {
            double dc = c.distSqr(p.blockPosition());
            if (dc >= d || !olhar.test(c) || !livre(b, l, c)) continue;
            Container k = Actions.ContainerOp.containerAt(l, c);
            if (k == null) continue;
            Map<String, Integer> tem = new java.util.HashMap<>();
            for (int i = 0; i < k.getContainerSize(); i++) if (simples(k.getItem(i))) tem.merge(Inv.id(k.getItem(i).getItem()), k.getItem(i).getCount(), Integer::sum);
            String qual = tem.keySet().stream().filter(ids::contains).max(java.util.Comparator.comparingInt(tem::get)).orElse(null);
            if (qual == null) continue;
            melhor = new Achado(c, qual, tem.get(qual));
            d = dc;
        }
        return melhor;
    }

    /** Walks there (never digging nor putting blocks down) and takes only this many of one plain item. */
    static final class Pegar extends Action {
        private final BlockPos pos;
        private final String item;
        private final int quer;
        private PathSearch.Goal indo;

        /** Times it got there and still could not open it. */
        private int chegou;

        Pegar(BlockPos pos, String item, int quer) {
            super("container");
            this.pos = pos;
            this.item = item;
            this.quer = quer;
        }

        @Override
        void tick(Bot b, ServerPlayer p) {
            snapshot(p);
            status = "taking " + quer + " " + item.replace("minecraft:", "") + " from the free chest at " + Actions.fmt(pos);
            if (!Posto.usa(p, pos)) {
                // A fight on the way takes the walk away: on again, it is no reason to give the chest up.
                if (indo == null || !b.nav.indoPara(indo)) b.nav.go(indo = Posto.ate(new World(p.level()), pos), false);
                Nav.St st = b.nav.tick(p);
                if (st != Nav.St.FAILED && (st != Nav.St.ARRIVED || Posto.usa(p, pos) || ++chegou < 5)) return;
                b.nav.stop(p);
                fail("no way to the chest at " + Actions.fmt(pos) + " without digging (" + b.nav.error + ")");
                return;
            }
            if (indo != null) b.nav.stop(p);
            // Asked again here: it may have been closed, or joined by another half, while it walked.
            Container c = livre(b, p.level(), pos) ? Actions.ContainerOp.containerAt(p.level(), pos) : null;
            if (c == null) {
                fail("the chest at " + Actions.fmt(pos) + " is not free any more");
                return;
            }
            net.minecraft.world.phys.Vec3 meio = net.minecraft.world.phys.Vec3.atCenterOf(pos);
            Body.lookAt(p, meio);
            c.startOpen(p);
            b.later(25, () -> c.stopOpen(p));
            int falta = quer;
            for (int i = 0; i < c.getContainerSize() && falta > 0; i++) {
                ItemStack s = c.getItem(i);
                if (!simples(s) || !Inv.id(s.getItem()).equals(item)) continue;
                int n = Math.min(falta, s.getCount());
                ItemStack parte = s.copyWithCount(n);
                p.getInventory().add(parte); // what did not fit stays in "parte"
                int foi = n - parte.getCount();
                s.shrink(foi);
                falta -= foi;
                if (foi < n) break;
            }
            c.setChanged();
            if (falta == quer) fail("nothing of " + item + " could be taken from the chest at " + Actions.fmt(pos));
            else {
                ClaudeCompanion.LOG.info("BAU_USADO em={} item={} qtd={}", Actions.fmt(pos), item, quer - falta);
                ok("took " + (quer - falta) + " " + item.replace("minecraft:", "") + "." + gained(p));
            }
        }
    }
}
