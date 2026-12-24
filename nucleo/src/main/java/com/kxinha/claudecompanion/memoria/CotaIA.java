package com.kxinha.claudecompanion.memoria;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.kxinha.claudecompanion.bot.JanelaPorHora;

/**
 * Teto de chamadas à IA que ninguém pediu (10 por hora), numa janela só para todos os motivos. Usa a
 * {@link JanelaPorHora} que já limita a fila vazia. O {@code FreioIA} (tarefas seguidas) continua à parte.
 *
 * <p>Continuar o que o dono pediu é livre enquanto avança: da 4ª continuação seguida sem progresso em diante, conta como
 * própria. Os outros jogadores têm um teto cada um e outro somado, que não tira nada do dono.
 */
public final class CotaIA {
    /**
     * FALA: alguém falou. CONTINUACAO: fim ou problema de algo que alguém pediu. PROPRIA: ninguém pediu (fila vazia,
     * batimento, evento sem autor).
     */
    public enum Motivo { FALA, CONTINUACAO, PROPRIA }

    public record Resposta(boolean pode, String aviso) {}

    /** Continuações seguidas sem progresso que ainda não contam. */
    static final int SEM_PROGRESSO = 3;
    /** Soma de todos os outros jogadores, por hora. */
    public static final int TETO_OUTROS = 20;

    private final UUID dono;
    /** O teto é conferido aqui, a cada pedido: a configuração pode mudar com o mundo aberto. */
    private final JanelaPorHora proprias = new JanelaPorHora(Integer.MAX_VALUE);
    private final Map<UUID, JanelaPorHora> outros = new HashMap<>();
    private final JanelaPorHora somaOutros = new JanelaPorHora(TETO_OUTROS);
    private int paradas;
    private long ultimoAviso;
    private boolean avisou;

    public CotaIA(UUID dono) {
        this.dono = dono;
    }

    /**
     * quem: de quem é a fala ou o pedido. O dono não tem teto. Cada outro jogador tem o seu, do mesmo tamanho, para não
     * gastar os tokens do dono. Sem autor, conta como própria.
     */
    public synchronized Resposta pedir(Motivo motivo, UUID quem, int limite, long agoraMs) {
        boolean propria = motivo == Motivo.PROPRIA || quem == null;
        if (!propria && quem.equals(dono)) {
            if (motivo == Motivo.FALA) paradas = 0;
            else if (paradas < SEM_PROGRESSO) paradas++;
            else propria = true;
            if (!propria) return new Resposta(true, "");
        }
        if (!propria) {
            outros.values().removeIf(j -> j.usados(agoraMs) == 0);
            JanelaPorHora j = outros.computeIfAbsent(quem, k -> new JanelaPorHora(Integer.MAX_VALUE));
            // O somado por último: negado pelo teto de cada um, não gasta a vaga dos outros.
            return new Resposta(j.usados(agoraMs) < limite && somaOutros.permitir(agoraMs) && j.permitir(agoraMs), "");
        }
        if (proprias.usados(agoraMs) < limite) return new Resposta(proprias.permitir(agoraMs), "");
        if (avisou && agoraMs - ultimoAviso < JanelaPorHora.HORA_MS) return new Resposta(false, "");
        avisou = true;
        ultimoAviso = agoraMs;
        return new Resposta(false, "Cheguei ao limite de " + limite + " consultas à IA por hora sem pedido. Sigo só com a lista até abrir vaga.");
    }

    /** O trabalho do dono avançou (item novo, tarefa concluída): as continuações voltam a ser livres. */
    public synchronized void progrediu() {
        paradas = 0;
    }

    public synchronized int usadas(long agoraMs) {
        return proprias.usados(agoraMs);
    }
}
