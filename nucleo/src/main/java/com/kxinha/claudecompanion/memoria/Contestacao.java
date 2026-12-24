package com.kxinha.claudecompanion.memoria;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import com.kxinha.claudecompanion.bot.TaskQueueCore;

/**
 * Uma linha com problema, prova com número e alternativa, dita enquanto ele já cumpre. Nunca atrasa nem recusa a
 * ordem: devolve só o texto, ou vazio. Montada pelo mod, sem tokens. Usar na thread do servidor.
 */
public final class Contestacao {
    static final int MAXIMO = 220, POUCOS_DADOS = 3, CASOS_PARA_JULGAR = 5;
    static final double ERRA_MUITO = 0.60, PIORA = 1.20;

    /**
     * ordem: o texto da ordem (repetida, é a mesma chave). problema: "Por essa caverna morri 1 vez em 5". alternativa:
     * "Pela escada leva 4 min e nunca morri". fazendo: "Vou pela caverna". dados: tentativas por trás do número. risco:
     * quanto maior, pior; serve para notar que piorou.
     */
    public record Caso(String assunto, String ordem, String problema, String alternativa, String fazendo, int dados, double risco) {}

    private record Dita(String problema, double risco) {}

    private static final class Placar {
        int certas, erradas;
    }

    private final Map<String, Dita> ditas = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Dita> e) {
            return size() > 64;
        }
    };
    private final Map<String, Placar> placar = new HashMap<>();

    public String montar(Caso c) {
        if (c == null || c.ordem() == null || TaskQueueCore.exactControl(c.ordem()) != null) return "";
        String problema = parte(c.problema()), alternativa = parte(c.alternativa()), fazendo = parte(c.fazendo());
        // Sem número não é prova; sem alternativa é só reclamação.
        if (c.dados() < 1 || !Double.isFinite(c.risco()) || problema.chars().noneMatch(Character::isDigit) || alternativa.isEmpty() || fazendo.isEmpty()) return "";
        if (exigeMais(c.assunto()) && c.dados() < POUCOS_DADOS) return "";
        String indicio = c.dados() >= POUCOS_DADOS ? "" : " (indício: só " + c.dados() + (c.dados() == 1 ? " tentativa)" : " tentativas)");
        String linha = problema + indicio + ". " + alternativa + ". " + fazendo + ", como você pediu; se preferir a outra, diga 'troca'.";
        if (linha.length() > MAXIMO) return ""; // cortar no meio mudaria o número da prova
        Dita d = ditas.get(c.ordem());
        // O mesmo perigo com outro número: "1 vez em 5" e "2 vezes em 9" são o mesmo tema.
        String tema = problema.replaceAll("[\\d.,]+", "#").replaceAll("(es|s)\\b", "");
        if (d != null && d.problema().equals(tema) && (c.risco() <= d.risco() || c.risco() < d.risco() * PIORA)) return "";
        ditas.put(c.ordem(), new Dita(tema, c.risco()));
        return linha;
    }

    /** Depois se viu quem estava certo. O chamador também anota em {@link Regras#contestacao}. */
    public void julgar(String assunto, boolean eleEstavaCerto) {
        Placar p = placar.computeIfAbsent(assunto == null ? "" : assunto, k -> new Placar());
        if (eleEstavaCerto) p.certas++;
        else p.erradas++;
    }

    /** Errou 60 % ou mais neste assunto, em 5 casos ou mais: só contesta com prova melhor. */
    public boolean exigeMais(String assunto) {
        Placar p = placar.get(assunto == null ? "" : assunto);
        return p != null && p.certas + p.erradas >= CASOS_PARA_JULGAR && p.erradas >= ERRA_MUITO * (p.certas + p.erradas);
    }

    private static String parte(String s) {
        String r = Pista.limpar(s, Pista.MAXIMO);
        while (r.endsWith(".")) r = r.substring(0, r.length() - 1).strip();
        return r;
    }
}
