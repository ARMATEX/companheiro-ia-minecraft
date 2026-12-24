package com.kxinha.claudecompanion.bot;

import com.kxinha.claudecompanion.portas.Lugares;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;

/** 26.1 adapter of the Lugares port. Server thread. */
final class Lugares26 implements Lugares {
    private final MinecraftServer server;

    Lugares26(MinecraftServer server) {
        this.server = server;
    }

    ServerLevel nivel(String dimensao) {
        return server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(dimensao)));
    }

    @Override
    public int contarNoBau(String dimensao, int x, int y, int z, String item) {
        ServerLevel l = nivel(dimensao);
        BlockPos pos = new BlockPos(x, y, z);
        if (l == null || !l.isLoaded(pos)) return -1;
        Container c = Actions.ContainerOp.containerAt(l, pos);
        if (c == null) return -1;
        int n = 0;
        for (int i = 0; i < c.getContainerSize(); i++) if (!c.getItem(i).isEmpty() && Inv.id(c.getItem(i).getItem()).equals(item)) n += c.getItem(i).getCount();
        return n;
    }
}
