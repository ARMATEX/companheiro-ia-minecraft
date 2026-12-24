package com.kxinha.claudecompanion.bot;

import com.kxinha.claudecompanion.ClaudeCompanion;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 26.1 side of the placement registry: logs and wood blocks placed by a player or the bot, from
 * the NeoForge place and break events, kept with the world through the Armazem port. Server thread.
 */
public final class Construcoes26 {
    private Construcoes26() {}

    private static final String CHAVE = "construcoes", CHAVE_FORNALHAS = "fornalhas", JOGADOR = "jogador", LOTE = "lote-", LIVRE = "bau-livre-";
    /** Furnaces by who put them down: each companion by its uuid, any player as one; and where a companion's batch is. */
    private static volatile RegistroConstrucoes fornalhas = new RegistroConstrucoes();
    private static volatile RegistroConstrucoes registro = new RegistroConstrucoes();
    private static volatile Armazem26 armazem;

    static void abrir(MinecraftServer server) {
        armazem = new Armazem26(server);
        try {
            registro = RegistroConstrucoes.deTexto(armazem.lerDoMundo(CHAVE));
            fornalhas = RegistroConstrucoes.deTexto(armazem.lerDoMundo(CHAVE_FORNALHAS));
            ClaudeCompanion.LOG.info("CONSTRUCOES_REGISTRADAS {} blocos, {} fornalhas", registro.tamanho(), fornalhas.tamanho());
        } catch (RuntimeException e) {
            ClaudeCompanion.LOG.warn("placement registry unavailable", e);
            registro = new RegistroConstrucoes();
            fornalhas = new RegistroConstrucoes();
        }
    }

    /** Copied into the world data right before the world is saved (only when it changed). */
    public static void salvar() {
        Armazem26 a = armazem;
        if (a == null) return;
        try {
            if (registro.mudou()) a.gravarComOMundo(CHAVE, registro.paraTexto());
            if (fornalhas.mudou()) a.gravarComOMundo(CHAVE_FORNALHAS, fornalhas.paraTexto());
        } catch (RuntimeException e) {
            ClaudeCompanion.LOG.warn("placement registry not saved", e);
        }
    }

    static void fechar() {
        salvar();
        armazem = null;
        registro = new RegistroConstrucoes();
        fornalhas = new RegistroConstrucoes();
        deOutros.clear();
    }

    private static boolean madeira(BlockState s) {
        return s.is(net.minecraft.tags.BlockTags.LOGS);
    }

    /**
     * Spots where somebody put a block down this session, less those a companion did: what stands there is not a tower or a
     * shelter of the bot to take down, even if it had a block of its own there before.
     */
    private static final java.util.Set<String> deOutros = java.util.Collections.newSetFromMap(new java.util.LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> e) {
            return size() > 8000;
        }
    });

    static boolean deOutro(Level lvl, BlockPos pos) {
        return deOutros.contains(dim(lvl) + "/" + pos.asLong());
    }

    /** NeoForge EntityPlaceEvent (players, the bot included): Body.place says right after when it was the bot, and takes the credit again. */
    public static void evento(Level lvl, BlockPos pos, BlockState s) {
        if (lvl.isClientSide()) return;
        deOutros.add(dim(lvl) + "/" + pos.asLong());
        BotManager.semCredito(pos);
        colocado(lvl, pos, s);
    }

    /** Logs and furnaces are remembered. */
    public static void colocado(Level lvl, BlockPos pos, BlockState s) {
        if (lvl.isClientSide()) return;
        if (fornalha(s)) {
            fornalhas.removerDeTodos(dim(lvl), pos.asLong());
            fornalhas.registrar(JOGADOR + "/" + dim(lvl), pos.asLong());
        }
        if (s.getBlock() instanceof net.minecraft.world.level.block.ChestBlock || s.getBlock() instanceof net.minecraft.world.level.block.BarrelBlock)
            fornalhas.removerDeTodos(dim(lvl), pos.asLong()); // another chest than the one that was freed there
        if (!madeira(s)) return;
        registro.registrar(lvl.dimension().identifier().toString(), pos.asLong());
    }

    /** NeoForge BreakEvent: the entry leaves with the block. */
    public static void quebrado(Level lvl, BlockPos pos) {
        if (lvl.isClientSide()) return;
        registro.remover(lvl.dimension().identifier().toString(), pos.asLong());
        fornalhas.removerDeTodos(dim(lvl), pos.asLong());
        deOutros.remove(dim(lvl) + "/" + pos.asLong());
        BotManager.semCredito(pos);
    }

    private static String dim(Level lvl) {
        return lvl.dimension().identifier().toString();
    }

    private static boolean fornalha(BlockState s) {
        return s.getBlock() instanceof net.minecraft.world.level.block.AbstractFurnaceBlock;
    }

    /** Right after the placement event: it was this companion who put it down. */
    static void colocadoPor(java.util.UUID bot, Level lvl, BlockPos pos, BlockState s) {
        if (lvl.isClientSide()) return;
        deOutros.remove(dim(lvl) + "/" + pos.asLong());
        if (!fornalha(s)) return;
        fornalhas.removerDeTodos(dim(lvl), pos.asLong());
        fornalhas.registrar(bot + "/" + dim(lvl), pos.asLong());
    }

    /** This companion put that furnace there: the only kind it uses without being told to. */
    static boolean fornalhaDele(java.util.UUID bot, Level lvl, BlockPos pos) {
        return fornalhas.contem(bot + "/" + dim(lvl), pos.asLong());
    }

    /** A player put it there: his, never used nor emptied unless he says so. */
    static boolean fornalhaDeJogador(Level lvl, BlockPos pos) {
        return fornalhas.contem(JOGADOR + "/" + dim(lvl), pos.asLong());
    }

    /** What is in that furnace this companion put in (kept with the world: how a batch is found again without its receipt). */
    static void lote(java.util.UUID bot, Level lvl, BlockPos pos, boolean dentro) {
        if (dentro) fornalhas.registrar(LOTE + bot + "/" + dim(lvl), pos.asLong());
        else fornalhas.remover(LOTE + bot + "/" + dim(lvl), pos.asLong());
    }

    static boolean temLote(java.util.UUID bot, Level lvl, BlockPos pos) {
        return fornalhas.contem(LOTE + bot + "/" + dim(lvl), pos.asLong());
    }

    /** dono: who freed it, for his own companion only. */
    static void liberarBau(java.util.UUID dono, Level lvl, BlockPos pos, boolean livre) {
        if (livre) fornalhas.registrar(LIVRE + dono + "/" + dim(lvl), pos.asLong());
        else fornalhas.remover(LIVRE + dono + "/" + dim(lvl), pos.asLong());
    }

    /** The owner said this half may be used (Bau.livre asks for both). */
    static boolean bauLivre(java.util.UUID dono, Level lvl, BlockPos pos) {
        return fornalhas.contem(LIVRE + dono + "/" + dim(lvl), pos.asLong());
    }

    static java.util.Set<Long> bausLivres(java.util.UUID dono, Level lvl) {
        return fornalhas.todos(LIVRE + dono + "/" + dim(lvl));
    }

    static boolean perto(Level lvl, BlockPos pos, int r) {
        return registro.perto(lvl.dimension().identifier().toString(), pos.getX(), pos.getY(), pos.getZ(), r);
    }

    static boolean registrado(Level lvl, BlockPos pos) {
        return registro.contem(lvl.dimension().identifier().toString(), pos.asLong());
    }
}
