package com.kxinha.claudecompanion.bot;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What it dropped, death by death: each with its own list, deadline and number of trips, so dying again (with next to
 * nothing on it, before anything was decided) never makes it forget the things of the first. Pure.
 */
public final class MortesComItens {
    /** At most this many trips for the things of one death, and this many deaths remembered. */
    public static final int VIAGENS = 2, GUARDA = 4;

    public static final class Caida {
        public final Insistencia.Morte onde;
        /** The backpack right before that death. */
        public final Map<String, Integer> tinha;
        public final boolean queimou;
        private int viagens;
        private boolean decidir = true;

        private Caida(Insistencia.Morte onde, Map<String, Integer> tinha, boolean queimou) {
            this.onde = onde;
            this.tinha = new TreeMap<>(tinha);
            this.queimou = queimou;
        }

        /** Trips, counting the one being decided. */
        public int viagens() { return viagens; }

        /** What is not back in the backpack. */
        public Map<String, Integer> perdidos(Map<String, Integer> agora) {
            Map<String, Integer> r = new TreeMap<>(tinha);
            agora.forEach((k, v) -> r.computeIfPresent(k, (i, n) -> n > v ? n - v : null));
            return r;
        }
    }

    private final List<Caida> l = new ArrayList<>();
    private boolean nova;

    /** iaBuscar: when (Morte.quando) the death was whose things it was on its way to, 0 when it was not: those are decided again. */
    public void morreu(Insistencia.Morte m, Map<String, Integer> tinha, boolean queimou, long iaBuscar) {
        nova = true;
        for (Caida c : l) if (iaBuscar != 0 && c.onde.quando() == iaBuscar) c.decidir = true;
        // The exact deadline is asked when deciding: drops only grow old while their place is loaded.
        l.removeIf(c -> !c.decidir && c.viagens >= VIAGENS || m.quando() - c.onde.quando() > Insistencia.DURA * 4L);
        if (!tinha.isEmpty()) l.add(new Caida(m, tinha, queimou));
        if (l.size() > GUARDA) l.remove(0);
    }

    public void esquecer() {
        l.clear();
        nova = false;
    }

    /** It came back to life and nothing was decided about it yet. */
    public boolean ha() { return nova; }

    /** Those to decide about now, the newest first; each counts as one trip more, and is left out after the last. */
    public List<Caida> aDecidir() {
        nova = false;
        List<Caida> r = new ArrayList<>();
        for (int i = l.size() - 1; i >= 0; i--) {
            Caida c = l.get(i);
            if (!c.decidir) continue;
            c.decidir = false;
            if (++c.viagens <= VIAGENS) r.add(c);
        }
        return r;
    }
}
