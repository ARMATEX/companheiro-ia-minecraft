package com.kxinha.claudecompanion.bot;

import java.util.List;
import java.util.UUID;

/**
 * On whose behalf an AI turn runs. A turn without a chat line used to have nobody behind it, so every
 * action in it was refused as "only the owner may request tasks". Pure.
 */
public final class SolicitanteTurno {
    private SolicitanteTurno() {}

    /**
     * chat: who spoke (null when nobody did). objetivo: an active goal, always the owner's. eventos: who asked for the
     * work each pending event came from, null for things nobody asked for (death, hunger, damage): those give no authority.
     */
    public static UUID de(UUID dono, UUID chat, boolean objetivo, List<UUID> eventos) {
        if (chat != null) return chat;
        if (objetivo || eventos.contains(dono)) return dono;
        for (UUID q : eventos) if (q != null) return q;
        return null;
    }

    /**
     * The other player whose turn it is because of what ended for them, with no line from anybody: all that is urgent is
     * theirs. Null when some of it is the owner's or nobody's: then "de" decides. Without this an active goal would take
     * every turn, and what waits for them would call the AI again and again.
     */
    public static UUID soDeOutro(UUID dono, List<UUID> urgentes) {
        if (urgentes.isEmpty() || urgentes.stream().anyMatch(q -> !visita(dono, q))) return null;
        return urgentes.get(0);
    }

    /** A turn of somebody else than the owner: own conversation, only talks. Nobody asking (null) is the owner's conversation, without authority. */
    public static boolean visita(UUID dono, UUID solicitante) {
        return solicitante != null && !solicitante.equals(dono);
    }

    /**
     * Whose lines go into the next turn: the owner's if they spoke, else those of whoever spoke first. Never two people in
     * one turn: it acts with the authority of one, and a stranger's line in it would be obeyed as the owner's.
     *
     * trabalho: the owner's work has something for the AI (a task ended, the goal). It takes turns with the others' talk,
     * so somebody who never stops talking cannot hold the owner's goal back. Null: a turn without any line.
     */
    public static UUID proximo(UUID dono, List<UUID> falas, boolean trabalho, boolean ultimoFoiVisita) {
        if (falas.contains(dono)) return dono;
        return falas.isEmpty() || trabalho && ultimoFoiVisita ? null : falas.get(0);
    }

    /** Does this event go into that turn? What nobody asked for (death, hunger) is for the owner's conversation; a visitor gets only their own. */
    public static boolean entra(UUID dono, UUID quem, UUID solicitante) {
        if (visita(dono, solicitante)) return solicitante.equals(quem);
        return quem == null || quem.equals(solicitante);
    }
}
