package com.kxinha.claudecompanion.calc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.kxinha.claudecompanion.bot.CustoRota;

/**
 * Por onde ele veio desde o começo da tarefa, para saber quanto custa voltar sem procurar rota. Voltas são desfeitas ao
 * passar perto de onde já esteve, então andar em círculos não deixa o começo mais longe. Tempos em ticks, os de
 * {@link CustoRota}. Usar na thread do servidor.
 */
public final class Trilha {
    static final int MAXIMO = 4096;
    /** Mais que isto num tick não é andar: portal, teleporte, renascer. */
    static final int SALTO = 8;

    /** ticks e niveis: a volta inteira daqui até o começo. niveis: blocos a pôr (ou cavar em escada) para subir onde ele caiu. */
    private record Celula(int x, int y, int z, double ticks, int niveis) {}

    private final List<Celula> celulas = new ArrayList<>();
    private final Map<Long, Integer> indice = new HashMap<>();

    /** jaLonge: ticks até o começo da tarefa que esta trilha não viu (mundo reaberto, outra tarefa no meio). */
    public void comecar(int x, int y, int z, double jaLonge) {
        celulas.clear();
        indice.clear();
        por(new Celula(x, y, z, jaLonge, 0));
    }

    /**
     * Ele está nesta célula agora, apoiado. livre: escada, água ou andaime, onde sobe sem gastar bloco. Falso se foi um
     * salto: a trilha ficou para trás e tem de recomeçar.
     */
    public boolean passo(int x, int y, int z, boolean livre) {
        Celula antes = celulas.get(celulas.size() - 1);
        if (antes.x() == x && antes.y() == y && antes.z() == z) return true;
        if (Math.max(Math.abs(antes.x() - x), Math.abs(antes.z() - z)) > SALTO) return false;
        int perto = celulas.size() - 1;
        for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++)
            perto = Math.min(perto, indice.getOrDefault(chave(x + dx, y + dy, z + dz), perto));
        while (celulas.size() > perto + 1) {
            Celula c = celulas.remove(celulas.size() - 1);
            indice.remove(chave(c.x(), c.y(), c.z()), celulas.size());
        }
        Celula a = celulas.get(perto);
        if (a.x() == x && a.y() == y && a.z() == z) return true;
        if (celulas.size() >= MAXIMO) encurtar();
        double h = Math.hypot(a.x() - x, a.z() - z) * CustoRota.ANDAR;
        int sobe = a.y() - y, niveis = 0;
        double t;
        if (livre) t = h + (sobe > 0 ? sobe * CustoRota.ESCADA_SUBIR : -sobe * CustoRota.ESCADA_DESCER);
        else if (sobe <= 1) t = Math.max(h, sobe == 1 ? CustoRota.SUBIR : CustoRota.queda(-sobe));
        else {
            niveis = sobe - 1;
            t = h + sobe * CustoRota.SUBIR + niveis * CustoRota.COLOCAR;
        }
        por(new Celula(x, y, z, a.ticks() + t, a.niveis() + niveis));
        return true;
    }

    public double ticks() {
        return celulas.isEmpty() ? 0 : celulas.get(celulas.size() - 1).ticks();
    }

    public int niveis() {
        return celulas.isEmpty() ? 0 : celulas.get(celulas.size() - 1).niveis();
    }

    int tamanho() {
        return celulas.size();
    }

    private void por(Celula c) {
        indice.put(chave(c.x(), c.y(), c.z()), celulas.size());
        celulas.add(c);
    }

    /** Fica uma célula sim, outra não; a soma da volta já está em cada uma. */
    private void encurtar() {
        List<Celula> l = new ArrayList<>(celulas);
        celulas.clear();
        indice.clear();
        for (int i = 0; i < l.size(); i++) if (i % 2 == 0 || i == l.size() - 1) por(l.get(i));
    }

    private static long chave(int x, int y, int z) {
        return (x & 0x3FFFFFFL) << 38 | (z & 0x3FFFFFFL) << 12 | y & 0xFFFL;
    }
}
