package com.kxinha.claudecompanion.portas;

/** Port: reading places of the world. Each game version implements it. Pure Java. */
public interface Lugares {
    /**
     * How many of item ("minecraft:iron_ingot") the container at x y z in dimensao holds; -1 when the chunk is not
     * loaded or there is no container (a receipt is never judged with -1).
     */
    int contarNoBau(String dimensao, int x, int y, int z, String item);
}
