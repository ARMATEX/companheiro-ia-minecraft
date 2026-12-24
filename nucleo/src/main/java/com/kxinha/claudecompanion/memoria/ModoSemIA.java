package com.kxinha.claudecompanion.memoria;

import java.util.Locale;

/**
 * Sem tokens ou sem internet: a lista, os reflexos e as frases curtas seguem; só o entendimento de pedidos novos para.
 * O texto do erro nunca vai ao chat (pode ter caminho ou chave). A espera entre tentativas continua na BotSession.
 */
public final class ModoSemIA {
    public enum Motivo {
        PROGRAMA("não achei o programa dela"), CONTA("a conta não está conectada"), COTA("acabou a cota de uso"),
        REDE("sem conexão"), TEMPO("ela demorou demais"), OUTRO("ela deu erro");

        final String texto;

        Motivo(String texto) {
            this.texto = texto;
        }
    }

    static final long ENTRE_AVISOS_MS = 5 * 60_000;

    private Motivo motivo;
    private long ultimoAviso;
    private boolean avisouAlgum, avisouQueda;

    /** Uma chamada falhou. Devolve o aviso para o chat, ou vazio. Caindo e voltando, fala no máximo a cada 5 min. */
    public synchronized String falhou(Motivo m, long agoraMs) {
        motivo = m == null ? Motivo.OUTRO : m;
        return avisouQueda || !vez(agoraMs) ? "" : texto();
    }

    /** Uma chamada deu certo. Só avisa a volta se avisou a queda. */
    public synchronized String funcionou() {
        boolean avisar = motivo != null && avisouQueda;
        motivo = null;
        avisouQueda = false;
        return avisar ? "A IA voltou; já entendo pedidos novos." : "";
    }

    /** Alguém pediu algo que só a IA entende, com ela fora. */
    public synchronized String falaLivre(long agoraMs) {
        return motivo == null || !vez(agoraMs) ? "" : texto();
    }

    public synchronized boolean fora() {
        return motivo != null;
    }

    public synchronized Motivo motivo() {
        return motivo;
    }

    private String texto() {
        return "Estou sem a IA (" + motivo.texto + "); sigo a lista e as frases curtas, mas não entendo pedidos novos.";
    }

    private boolean vez(long agoraMs) {
        if (avisouAlgum && agoraMs - ultimoAviso < ENTRE_AVISOS_MS) return false;
        avisouAlgum = avisouQueda = true;
        ultimoAviso = agoraMs;
        return true;
    }

    /** O motivo pelo texto do erro do programa. */
    public static Motivo classificar(String erro) {
        String e = erro == null ? "" : erro.toLowerCase(Locale.ROOT);
        if (tem(e, "could not find the claude", "no such file", "createprocess error")) return Motivo.PROGRAMA;
        if (tem(e, "usage limit", "rate limit", "rate_limit", "credit balance", "quota", "limit reached", "hit your limit", " 429")) return Motivo.COTA;
        if (tem(e, "not logged in", "/login", "api key", "authentication", "unauthorized", " 401")) return Motivo.CONTA;
        if (tem(e, "enotfound", "econnrefused", "econnreset", "etimedout", "eai_again", "fetch failed", "network", "connection error", "unable to connect"))
            return Motivo.REDE;
        if (tem(e, "timed out", "timeout", "took longer than")) return Motivo.TEMPO;
        return Motivo.OUTRO;
    }

    private static boolean tem(String e, String... partes) {
        for (String p : partes) if (e.contains(p)) return true;
        return false;
    }
}
