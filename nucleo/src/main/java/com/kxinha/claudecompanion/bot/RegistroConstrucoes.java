package com.kxinha.claudecompanion.bot;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Positions where a player or the bot placed a block of one kind, per dimension (logs; and, by who
 * placed them, "who/dimension", furnaces). Kept with the
 * world through the Armazem port; an entry leaves when the block is broken. Pure.
 */
public final class RegistroConstrucoes {
    private final Map<String, Set<Long>> porDim = new HashMap<>();
    private boolean mudou;

    public boolean contem(String dim, long pos) {
        Set<Long> s = porDim.get(dim);
        return s != null && s.contains(pos);
    }

    /** Something placed within r blocks of here. The positions are packed as the game does it (x 26 bits, z 26, y 12). */
    public boolean perto(String dim, int x, int y, int z, int r) {
        Set<Long> s = porDim.get(dim);
        if (s == null) return false;
        for (long l : s) {
            long dx = (l >> 38) - x, dz = (l << 26 >> 38) - z, dy = (l << 52 >> 52) - y;
            if (dx * dx + dy * dy + dz * dz <= (long) r * r) return true;
        }
        return false;
    }

    public void registrar(String dim, long pos) {
        if (porDim.computeIfAbsent(dim, k -> new HashSet<>()).add(pos)) mudou = true;
    }

    public void remover(String dim, long pos) {
        Set<Long> s = porDim.get(dim);
        if (s != null && s.remove(pos)) mudou = true;
    }

    public Set<Long> todos(String dim) {
        return Set.copyOf(porDim.getOrDefault(dim, Set.of()));
    }

    /** Whoever it was noted for: "who/dim" for every who. */
    public void removerDeTodos(String dim, long pos) {
        for (var e : porDim.entrySet()) if (e.getKey().endsWith("/" + dim) && e.getValue().remove(pos)) mudou = true;
    }

    public int tamanho() {
        int n = 0;
        for (Set<Long> s : porDim.values()) n += s.size();
        return n;
    }

    /** Changed since the last save (only then it is written with the world). */
    public boolean mudou() { return mudou; }

    /** "dim=l1,l2;dim2=..." — compact and stable. */
    public String paraTexto() {
        StringBuilder b = new StringBuilder();
        porDim.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            if (e.getValue().isEmpty()) return;
            if (b.length() > 0) b.append(';');
            b.append(e.getKey()).append('=');
            boolean first = true;
            for (long l : e.getValue().stream().sorted().toList()) {
                if (!first) b.append(',');
                b.append(l);
                first = false;
            }
        });
        mudou = false;
        return b.toString();
    }

    public static RegistroConstrucoes deTexto(String t) {
        RegistroConstrucoes r = new RegistroConstrucoes();
        if (t == null || t.isBlank()) return r;
        for (String parte : t.split(";")) {
            int eq = parte.indexOf('=');
            if (eq <= 0) continue;
            String dim = parte.substring(0, eq);
            for (String n : parte.substring(eq + 1).split(",")) {
                try {
                    r.porDim.computeIfAbsent(dim, k -> new HashSet<>()).add(Long.parseLong(n.trim()));
                } catch (NumberFormatException e) {
                    // a damaged entry is skipped
                }
            }
        }
        return r;
    }
}
