package com.kxinha.claudecompanion.bot;

/**
 * Loose brake on the AI chaining tasks by itself (tokens): after LIMITE tasks in a row with no word from the owner and
 * no active goal, the end of a task no longer wakes the model. Anything the owner says starts the count again. Pure.
 */
public final class FreioIA {
    public static final int LIMITE = 40;

    private int seguidas;

    /** A task ended. False when the model must not be called for it. */
    public boolean terminou(boolean objetivoAtivo) {
        if (objetivoAtivo) return true;
        if (seguidas < Integer.MAX_VALUE) seguidas++;
        return seguidas < LIMITE;
    }

    /** True only at the task that reached the limit: tell the owner once. */
    public boolean avisar() {
        return seguidas == LIMITE;
    }

    public void donoFalou() {
        seguidas = 0;
    }
}
