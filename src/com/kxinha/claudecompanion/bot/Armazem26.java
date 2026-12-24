package com.kxinha.claudecompanion.bot;

import com.kxinha.claudecompanion.portas.Armazem;

import net.minecraft.server.MinecraftServer;

/** 26.1 adapter of the Armazem port: the world's global SavedDataStorage (TarefasData). Server thread. */
final class Armazem26 implements Armazem {
    private final MinecraftServer server;

    Armazem26(MinecraftServer server) {
        this.server = server;
    }

    @Override
    public String lerDoMundo(String chave) {
        return TarefasData.of(server).get(chave);
    }

    @Override
    public void gravarComOMundo(String chave, String json) {
        TarefasData.of(server).put(chave, json);
    }
}
