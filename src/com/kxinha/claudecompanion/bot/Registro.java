package com.kxinha.claudecompanion.bot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.calc.CaixaPreta;
import com.kxinha.claudecompanion.portas.Armazem;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;

/** Game side of the CaixaPreta: what the last minute was like, written to the world folder when it dies. Server thread. */
final class Registro {
    private static final int MORTES = 5;
    /** Safe points and routes are noted at most this often. */
    private static final int SEGURO_A_CADA = 200, ROTA_A_CADA = 20;

    private final Bot b;
    private final CaixaPreta preta = new CaixaPreta();
    private int seguroEm = -SEGURO_A_CADA, rotaEm = -ROTA_A_CADA;

    Registro(Bot b) {
        this.b = b;
    }

    void dano(String fonte, float valor, BlockPos onde) {
        preta.registrar(System.currentTimeMillis(), CaixaPreta.Tipo.DANO, "", fonte + " " + Math.round(valor * 10) / 10.0 + " em " + Actions.fmt(onde));
    }

    /** A block changed ahead of it, on the route it was walking. */
    void mudou(BlockPos onde, String o) {
        preta.registrar(System.currentTimeMillis(), CaixaPreta.Tipo.MUDANCA_EXTERNA, Actions.fmt(onde), o);
    }

    void seguro(String conta) {
        if (b.tickCount - seguroEm < SEGURO_A_CADA) return;
        seguroEm = b.tickCount;
        ServerPlayer p = b.player();
        preta.registrarDecisaoSegura(System.currentTimeMillis(), "", conta + (p == null ? "" : " em " + Actions.fmt(p.blockPosition())));
    }

    void rota(World w, PathSearch.Result r) {
        if (r.steps().size() < 4 || b.tickCount - rotaEm < ROTA_A_CADA) return;
        rotaEm = b.tickCount;
        var fim = r.steps().get(r.steps().size() - 1).pos();
        // The word is what CaixaPreta looks for: only when there is some beside the route.
        boolean lava = r.risco() > 0 && r.steps().stream().limit(64).anyMatch(s -> lava(w, s.pos()));
        preta.registrar(System.currentTimeMillis(), CaixaPreta.Tipo.ESCOLHA_ROTA, "", r.steps().size() + " passos ate " + Actions.fmt(fim) + (lava ? ", com lava ao lado" : ""));
    }

    private static boolean lava(World w, BlockPos c) {
        for (Direction d : Direction.values()) {
            BlockState s = w.state(c.relative(d));
            if (s != null && World.isLava(s)) return true;
        }
        return false;
    }

    /** Writes the last minute down at once and returns the likely cause, always as a guess. */
    String morte(ServerPlayer p, String msg) {
        var m = preta.morte(System.currentTimeMillis(), msg);
        Path f = p.level().getServer().getWorldPath(LevelResource.ROOT).resolve("claudecompanion").resolve("caixa-preta-" + b.id() + ".md");
        try {
            String antes = Files.exists(f) ? Files.readString(f, StandardCharsets.UTF_8) : "";
            Armazem.gravarJa(f, CaixaPreta.juntar(antes, m.relatorio(Actions.fmt(p.blockPosition()) + " em " + p.level().dimension().identifier()), MORTES), x -> true);
        } catch (IOException | RuntimeException e) {
            ClaudeCompanion.LOG.warn("Nao gravei a caixa-preta em {}", f, e);
        }
        ClaudeCompanion.LOG.info("CAIXA_PRETA {}", m.texto());
        return m.resumo();
    }
}
