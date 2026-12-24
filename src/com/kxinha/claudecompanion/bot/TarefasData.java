package com.kxinha.claudecompanion.bot;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/**
 * Task lists of every companion, in the world's global data storage. Written to disk only with the world save
 * (setDirty), never on each change, so the list cannot be ahead of the world after a crash. Each bot's queue is kept
 * as an immutable JSON snapshot (Gson, unknown fields ignored, so older saves still load); the codec only joins them.
 */
public final class TarefasData extends SavedData {
    /** 2: tasks go on by themselves; what an older list left blocked or held is history. */
    static final int VERSAO = 2;

    private final Map<String, String> filas = new ConcurrentHashMap<>();

    static final Codec<TarefasData> CODEC = RecordCodecBuilder.create(i -> i.group(
            Codec.INT.optionalFieldOf("versao", VERSAO).forGetter(d -> VERSAO),
            Codec.unboundedMap(Codec.STRING, Codec.STRING).optionalFieldOf("filas", Map.of()).forGetter(d -> Map.copyOf(d.filas))
    ).apply(i, (v, f) -> {
        TarefasData d = new TarefasData();
        d.filas.putAll(f);
        return d;
    }));

    static final SavedDataType<TarefasData> TIPO = new SavedDataType<>(
            Identifier.fromNamespaceAndPath("claudecompanion", "tarefas"), TarefasData::new, CODEC);

    public TarefasData() {}

    static TarefasData of(MinecraftServer server) {
        return server.getDataStorage().computeIfAbsent(TIPO);
    }

    String get(String bot) { return filas.get(bot); }

    void put(String bot, String json) {
        if (json.equals(filas.put(bot, json))) return;
        setDirty();
    }
}
