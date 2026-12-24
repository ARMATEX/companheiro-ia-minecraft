package com.kxinha.claudecompanion.bot;

import java.util.ArrayDeque;

/** At most N events in any sliding hour (own AI calls nobody asked for). The clock is passed in. Pure. */
public final class JanelaPorHora {
    public static final long HORA_MS = 3_600_000L;
    private final int limite;
    private final ArrayDeque<Long> usos = new ArrayDeque<>();

    public JanelaPorHora(int limite) {
        this.limite = limite;
    }

    /** Takes a slot and says yes, or says no. The slot counts when it says yes, even if the caller then does nothing. */
    public boolean permitir(long agoraMs) {
        while (!usos.isEmpty() && agoraMs - usos.peekFirst() > HORA_MS) usos.pollFirst();
        if (usos.size() >= limite) return false;
        usos.addLast(agoraMs);
        return true;
    }

    public int usados(long agoraMs) {
        while (!usos.isEmpty() && agoraMs - usos.peekFirst() > HORA_MS) usos.pollFirst();
        return usos.size();
    }
}
