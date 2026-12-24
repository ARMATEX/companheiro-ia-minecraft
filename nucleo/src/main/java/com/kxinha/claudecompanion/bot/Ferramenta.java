package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.List;

/**
 * Optional tool (asked by the): is it faster to make a tool first than to break n blocks with what there is?
 * Total time with it = fetch the material + craft + break; it is made only when that is less than the time without it.
 * Counts this task only (what is left of the tool afterwards is not worth anything here). Times in ticks. Pure.
 */
public final class Ferramenta {
    private Ferramenta() {}

    /** Walk to the next block and pick the drop up; one block of walking; one crafting stop; making and placing a table. */
    static final int POR_BLOCO = 15, FABRICAR = 40, MESA = 20;
    static final double PASSO = 4.65;

    /** A tool that could be made: head = planks or cobblestone it takes, ticks per block with it, uses it has. */
    public record Opcao(String item, int cabeca, boolean pedra, int ticks, int usos) {}

    /**
     * What is free to use and how long it takes to get more. tTora/tPedra: ticks to break one with the tools at hand,
     * negative when there is none in reach. dTora/dPedra: blocks away, 0 when the task already goes there.
     */
    public record Material(int tabuas, int toras, int gravetos, int pedregulho, boolean mesa, int tTora, double dTora, int tPedra, double dPedra,
                           int sobraToras, int sobraPedras) {
        public Material(int tabuas, int toras, int gravetos, int pedregulho, boolean mesa, int tTora, double dTora, int tPedra, double dPedra) {
            this(tabuas, toras, gravetos, pedregulho, mesa, tTora, dTora, tPedra, dPedra, Integer.MAX_VALUE, Integer.MAX_VALUE);
        }

        /** How many logs and stones may be taken: when they are what the task mines, only what it does not need itself. */
        public Material comSobra(int deToras, int dePedras) {
            return new Material(tabuas, toras, gravetos, pedregulho, mesa, tTora, dTora, tPedra, dPedra, deToras, dePedras);
        }
    }

    /**
     * The n blocks: with the best tool carried (ticks, uses left) and, when it wears out, by hand; or, for a block that
     * needs a tool, with new ones made on the way (refazer, null when none can be made).
     */
    public record Bloco(int n, int tAtual, int usosAtual, int tMao, Refazer refazer) {
        public Bloco(int n, int tAtual, int usosAtual, int tMao) {
            this(n, tAtual, usosAtual, tMao, null);
        }

        private Bloco com(int blocos, Material sobra) {
            return new Bloco(blocos, tAtual, usosAtual, tMao, refazer == null ? null : new Refazer(refazer.nova(), sobra));
        }
    }

    /** The pickaxe made again each time one wears out, and the material free for it. */
    public record Refazer(Opcao nova, Material m) {
        /** Material and crafting of this many. What is out of reach adds no time: "without" is never made to look worse than it is. */
        long custo(int quantas) {
            if (quantas <= 0) return 0;
            int madeira = (m.mesa() ? 0 : 4) + 2 * (int) Math.ceil(Math.max(0, 2 * quantas - m.gravetos()) / 4.0) + (nova.pedra() ? 0 : nova.cabeca() * quantas);
            int toras = (int) Math.ceil(Math.max(0, madeira - m.tabuas() - 4 * m.toras()) / 4.0);
            int pedras = nova.pedra() ? Math.max(0, nova.cabeca() * quantas - m.pedregulho()) : 0;
            double t = quantas * FABRICAR + (m.mesa() ? 0 : MESA);
            if (toras > 0 && m.tTora() >= 0) t += toras * (m.tTora() + POR_BLOCO) + 2 * m.dTora() * PASSO;
            if (pedras > 0 && m.tPedra() >= 0) t += pedras * (m.tPedra() + POR_BLOCO) + 2 * m.dPedra() * PASSO;
            return (long) Math.ceil(t);
        }
    }

    /** What is left free after making o (its table stays there), so the same stick is not counted twice. */
    static Material sobra(Material m, Opcao o) {
        int madeira = (m.mesa() ? 0 : 4) + (m.gravetos() >= 2 ? 0 : 2) + (o.pedra() ? 0 : o.cabeca());
        int tabuas = m.tabuas() - madeira, toras = m.toras();
        while (tabuas < 0 && toras > 0) {
            toras--;
            tabuas += 4;
        }
        return new Material(Math.max(0, tabuas), toras, Math.max(0, m.gravetos() - 2), Math.max(0, m.pedregulho() - (o.pedra() ? o.cabeca() : 0)), true,
                m.tTora(), m.dTora(), m.tPedra(), m.dPedra(), m.sobraToras(), m.sobraPedras());
    }

    public record Escolha(String item, List<Requisitos.Passo> passos, long com, long sem) {}

    static long semFerramenta(Bloco b) {
        int a = Math.min(b.n(), b.usosAtual()), resto = b.n() - a;
        long t = (long) a * b.tAtual();
        if (b.refazer() == null) return t + (long) resto * b.tMao();
        Opcao nova = b.refazer().nova();
        return t + (long) resto * nova.ticks() + b.refazer().custo((resto + nova.usos() - 1) / nova.usos());
    }

    /** sobra: free material once o is made. */
    static long comFerramenta(Bloco b, Opcao o, Material sobra) {
        int a = Math.min(b.n(), o.usos());
        return (long) a * o.ticks() + semFerramenta(b.com(b.n() - a, sobra));
    }

    static long comFerramenta(Bloco b, Opcao o) {
        return comFerramenta(b, o, b.refazer() == null ? null : b.refazer().m());
    }

    /** Steps to make it and their time, or null when something is out of reach. */
    public static Escolha custo(Opcao o, Material m) {
        int precisa = (m.mesa() ? 0 : 4) + (m.gravetos() >= 2 ? 0 : 2) + (o.pedra() ? 0 : o.cabeca());
        int toras = (int) Math.ceil(Math.max(0, precisa - m.tabuas() - 4 * m.toras()) / 4.0);
        int pedras = o.pedra() ? Math.max(0, o.cabeca() - m.pedregulho()) : 0;
        if (toras > 0 && toras > m.sobraToras() || pedras > 0 && pedras > m.sobraPedras()) return null;
        if (toras > 0 && m.tTora() < 0 || pedras > 0 && m.tPedra() < 0) return null;
        List<Requisitos.Passo> passos = new ArrayList<>();
        double t = FABRICAR + (m.mesa() ? 0 : MESA);
        if (toras > 0) {
            passos.add(new Requisitos.Passo("mine", "#minecraft:logs", toras));
            t += toras * (m.tTora() + POR_BLOCO) + 2 * m.dTora() * PASSO;
        }
        if (pedras > 0) {
            passos.add(new Requisitos.Passo("mine", "minecraft:stone", pedras));
            t += pedras * (m.tPedra() + POR_BLOCO) + 2 * m.dPedra() * PASSO;
        }
        passos.add(new Requisitos.Passo("craft", o.item(), 1));
        return new Escolha(o.item(), passos, (long) Math.ceil(t), 0);
    }

    /** The fastest tool to make first, with both totals; null when none beats going on without it. */
    public static Escolha escolher(Bloco b, List<Opcao> opcoes, Material m) {
        long sem = semFerramenta(b);
        Escolha melhor = null;
        for (Opcao o : opcoes) {
            if (o.ticks() >= b.tAtual() && b.n() <= b.usosAtual()) continue;
            Escolha c = custo(o, m);
            if (c == null) continue;
            long com = c.com() + comFerramenta(b, o, sobra(m, o));
            if (com < sem && (melhor == null || com < melhor.com())) melhor = new Escolha(o.item(), c.passos(), com, sem);
        }
        return melhor;
    }

    // ---- Iron pickaxe, smelting while it mines

    /** One ingot in a furnace; loading it; taking the ingots out; changing tools. */
    static final int ABASTECER = 10, RETIRAR = 6, TROCAR = 5;
    public static final int FUNDIR = 200, FERROS = 3;

    /**
     * Iron and furnace free to use. barras: ingots; brutos: raw iron; repor: how many of the 3 come out of what the task
     * itself collects and must be mined again. fazFornalha: it still has to craft one. dFornalha: blocks to the furnace.
     * perto: blocks to mine near it; too few to fill the smelting time and the whole of it is waited for.
     */
    public record Ferro(int barras, int brutos, int repor, boolean fazFornalha, double dFornalha, int perto) {}

    /** Both totals, for the log; passos makes the pickaxe once the ingots are there. */
    public record Decisao(List<Requisitos.Passo> passos, long com, long sem, long espera, int comAtual, boolean paralelo) {
        /** Whenever it is faster in total, with no minimum gain. */
        public boolean vale() { return com < sem; }
    }

    /**
     * Iron pickaxe (o: ticks and uses with it) for the n blocks of b. Everything it costs is in "com": wood for sticks
     * and table, furnace, two trips to it, the wait left after the mining done meanwhile, crafting, changing tools and
     * mining again the iron it spends. Null when iron or wood is missing: it never goes looking for iron.
     */
    public static Decisao ferro(Bloco b, Opcao o, Material m, Ferro f) {
        int fundir = Math.max(0, FERROS - f.barras());
        if (f.brutos() < fundir) return null;
        Opcao semCabeca = new Opcao(o.item(), 0, false, o.ticks(), o.usos());
        Escolha feitura = custo(semCabeca, m);
        if (feitura == null) return null;
        int n = b.n() + f.repor();
        long com = feitura.com() + TROCAR + (long) f.repor() * POR_BLOCO;
        int k = 0;
        long espera = 0;
        if (fundir > 0) {
            int porBloco = b.tAtual() + POR_BLOCO;
            long forno = (long) fundir * FUNDIR;
            k = (int) Math.min(n, forno / porBloco);
            if (f.perto() < k) k = 0;
            espera = Math.max(0, forno - (long) k * porBloco);
            com += ABASTECER + RETIRAR + (f.fazFornalha() ? FABRICAR : 0) + (long) Math.ceil(4 * f.dFornalha() * PASSO) + espera;
        }
        // Blocks not done with it (while it smelts, and past its uses) go to the current pickaxe and the ones made after it.
        int comEla = Math.min(n - k, o.usos());
        Material resto = sobra(m, semCabeca);
        if (f.fazFornalha()) resto = new Material(resto.tabuas(), resto.toras(), resto.gravetos(), Math.max(0, resto.pedregulho() - 8), resto.mesa(),
                resto.tTora(), resto.dTora(), resto.tPedra(), resto.dPedra(), resto.sobraToras(), resto.sobraPedras());
        com += (long) comEla * o.ticks() + semFerramenta(b.com(n - comEla, resto));
        return new Decisao(feitura.passos(), com, semFerramenta(b), espera, k, k > 0);
    }
}
