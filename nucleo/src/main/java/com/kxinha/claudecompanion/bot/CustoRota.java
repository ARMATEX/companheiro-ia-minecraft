package com.kxinha.claudecompanion.bot;

/**
 * Time of each move of a path, in game ticks, from the speeds and the physics of the game (walking 4.317 blocks/s,
 * sprinting 5.612, jump of 0.42, gravity 0.08, drag 0.98). Danger and preference are kept apart, in the RISCO_ numbers:
 * they are not time, only how much time a detour around them is worth. Pure.
 */
public final class CustoRota {
    private CustoRota() {}

    // Time

    /** One block walking and one block sprinting. */
    public static final double ANDAR = 20 / 4.317, CORRER = 20 / 5.612;
    /** Sneaking is 0.3 of walking: it sneaks on a bridge. */
    public static final double AGACHADO = ANDAR / 0.3;
    /** Ladders: 0.1176 blocks a tick up (0.2, then gravity and drag), 0.15 down (the game's limit). */
    public static final double ESCADA_SUBIR = 1 / 0.1176, ESCADA_DESCER = 1 / 0.15;
    /** A jump straight back to the same height, and until the feet rest one block higher (the pace of a stairway up). */
    public static final int PULO_PLANO = pulo(0), SUBIR = pulo(1);
    /** Water: input 0.02 x 0.98 a tick, 0.8 of the speed kept; the current pushes 0.014; holding jump or sneak 0.04. */
    private static final double ACEL_AGUA = 0.0196, CORRENTE = 0.014, ACEL_VERTICAL = 0.04, AFUNDA = 0.005, FREIO_AGUA = 0.2;
    public static final double NADAR_SUBIR = FREIO_AGUA / (ACEL_VERTICAL - AFUNDA), NADAR_DESCER = FREIO_AGUA / (ACEL_VERTICAL + AFUNDA);
    /** The click that places a block and the 2 ticks Nav waits before the next one. */
    public static final double COLOCAR = 3;
    /** Bridge: place the block, then walk over it still sneaking. */
    public static final double PONTE = COLOCAR + AGACHADO;
    /** A tower is dug away on the way down: dirt by hand, 15 ticks a block. */
    public static final double DESMONTAR = 15;
    /** Tower: the jump (the block goes down in the air) and taking it down later. */
    public static final double TORRE = SUBIR + DESMONTAR;
    /** Nav stops one tick to start digging; between the blocks of a step the Digger goes on without a pause. */
    public static final double INICIO_CAVAR = 1;
    /** The Digger picks the best tool in the same tick it hits, so changing it takes no time. */
    public static final double TROCAR_FERRAMENTA = 0;
    /** Digging with the head under water, unless the helmet makes up for it, is this many times slower. */
    public static final double SUBMERSO = 5;
    /** A block that takes longer than this is not dug just to pass. */
    public static final int LIMITE_QUEBRA = 300;

    // Risk and preference: how many ticks of detour each is worth (the same number of steps as before this class)

    /** Each side with lava, fire, cactus and the like. */
    public static final double RISCO_PERIGO = 6 * ANDAR;
    /** A cell with the head under water. */
    public static final double RISCO_MERGULHO = 3 * ANDAR;
    /** Digging a block that touches water lets the water in. */
    public static final double RISCO_ENCHARCAR = 12 * ANDAR;
    /** Digging straight down hides what is under the feet and leaves a shaft nobody can climb back up. */
    public static final double RISCO_POCO = 14 * ANDAR;
    /** A staircase that turns right back digs away the steps above it: a 2x1 hole nobody can climb. */
    public static final double RISCO_VOLTA_ESCADA = 6 * ANDAR;
    /** A turn to the side keeps every step: only a preference for going straight. */
    public static final double RISCO_CURVA_ESCADA = ANDAR;
    /** Leaving, cell by cell, a place the trip has to stay out of. */
    public static final double RISCO_EVITADO = 10 * ANDAR;
    /** Each cell near where it died twice: a detour of up to 4 blocks for each is better; with no other way, it goes through. */
    public static final double RISCO_ONDE_MORREU = 4 * ANDAR;
    /** A sprint jump over two blocks can fall short. */
    public static final double RISCO_SALTO_LONGO = 2 * ANDAR;
    /** Each cell close to an enemy; more for a creeper, that blows up. */
    public static final double RISCO_INIMIGO = 10, RISCO_CREEPER = 20;
    public static final double PERTO_INIMIGO = 3, PERTO_CREEPER = 5;
    /** Each time a step failed in the last FALHA_DURA ticks. */
    public static final double FALHA = 200;
    public static final int FALHA_DURA = 600;

    /** Ticks a jump from the ground takes to come down to a height of alvo (0 or 1). */
    private static int pulo(double alvo) {
        double y = 0, v = 0.42;
        int t = 0;
        while (v > 0 || y > alvo) {
            y += v;
            v = (v - 0.08) * 0.98;
            t++;
        }
        return t;
    }

    /** Ticks to fall this many blocks from rest. */
    public static double queda(double blocos) {
        double y = 0, v = 0;
        int t = 0;
        while (y < blocos) {
            v = (v + 0.08) * 0.98;
            y += v;
            if (y >= blocos) return t + 1 - (y - blocos) / v;
            t++;
        }
        return t;
    }

    /** Off an edge and down: 0.8 of a block to clear it, then the fall, while it walks the rest of the way. */
    public static double descer(int blocos) {
        return 0.8 * ANDAR + Math.max(queda(blocos), 0.2 * ANDAR);
    }

    public static double passo(boolean corre) {
        return corre ? CORRER : ANDAR;
    }

    /** One block swimming. favor: how much the current goes the same way, from -1 (against) to 1; 0 in still water. */
    public static double nadar(double favor) {
        return FREIO_AGUA / (ACEL_AGUA + CORRENTE * Math.max(-1, Math.min(1, favor)));
    }

    /**
     * How many times slower it walks on a block with this speed factor (soul sand and honey: 0.4). The factor cuts the
     * speed every tick, and ground friction keeps 0.546 of what is left, so 0.4 comes out 1.7 times slower, not 2.5.
     */
    public static double lento(double fator) {
        return fator >= 1 ? 1 : (1 - 0.546 * Math.max(0, fator)) / (1 - 0.546);
    }

    /** The blocks of one step, already added up: nothing when there is nothing to dig. */
    public static double cavar(double ticks) {
        return ticks <= 0 ? 0 : INICIO_CAVAR + TROCAR_FERRAMENTA + ticks;
    }

    /** Steps of walking or sprinting that take this long, for the log and the user's rules, which are in steps. */
    public static double passos(double ticks, boolean corre) {
        return ticks / passo(corre);
    }

    public static double ticks(double passos, boolean corre) {
        return passos * passo(corre);
    }

    // Search

    /** Weight of the estimate for a trip of this many blocks: near the best path on short trips, quicker on long ones. */
    public static double peso(double blocos) {
        return blocos <= 32 ? 1.1 : 1.3;
    }

    /** From this many levels down on, the estimate of a descent is the whole time of it. */
    public static final int FUNDO = 16;

    /**
     * Expected time of digging one level of a staircase down: three blocks of stone. Without it a deep trip counts a
     * level as one block of walking and combs the whole surface first. Not more than with a wooden pickaxe (23 ticks):
     * by hand, looking for a way to walk down is right. Deep down also the start of the digging and the fall, less the
     * block of walking the straight line already counts: a few ticks short on each of 40 levels, and the search tries
     * every staircase there is until it runs out of nodes. Near the target, short is better: it finds the best one.
     */
    public static double descida(double ticksPedra, double niveis) {
        return 3 * Math.min(23, ticksPedra) + (niveis > FUNDO ? INICIO_CAVAR + descer(1) - ANDAR : 0);
    }

    /**
     * Expected time of digging one level of a staircase up out of the ground, the same three blocks. Counting a level as
     * one block of walking, the search combed everything around a cave before it tried to climb (40000 nodes for a tree
     * nine levels up). A long way up also the start of the digging and the jump, as in descida.
     */
    public static double subida(double ticksPedra, double niveis) {
        return 3 * Math.min(23, ticksPedra) + (niveis > FUNDO / 2 ? INICIO_CAVAR + SUBIR - ANDAR : 0);
    }

    /** Extra ticks of passing at this distance from an enemy. */
    public static double inimigo(double dist, boolean creeper) {
        return creeper ? dist < PERTO_CREEPER ? RISCO_CREEPER : 0 : dist < PERTO_INIMIGO ? RISCO_INIMIGO : 0;
    }
}
