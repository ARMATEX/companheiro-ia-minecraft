package com.kxinha.claudecompanion.painel;

import java.util.List;

/**
 * Foto da fila de um bot para o painel de desenvolvedor: copiada no tick no maximo 1x/s, lida pela thread HTTP.
 * Pura (Java 17, sem net.minecraft); so tipos simples, serializa direto com Gson.
 *
 * @param ativa     id da tarefa em andamento, 0 se nenhuma
 * @param agora     o que a acao atual diz que esta fazendo
 * @param requisito requisitos abertos do objetivo ("" se nenhum ou sem objetivo)
 * @param controle  controle curto em curso (pare, vem ca...) ou ""
 * @param incidentes o que o vigia achou por ultimo, do mais antigo ao mais novo
 * @param idle      modo de espera ("casa (12 64 -30, raio 6)") e o que ele faz nele agora ("indo para casa, 34 blocos")
 */
public record Foto(String bot, long ms, long ativa, String agora, String acao, String requisito, String objetivo,
        boolean pausado, String controle, long revisao, List<Tarefa> tarefas, String idle, String idleAgora, List<String> incidentes) {

    public Foto {
        incidentes = incidentes == null ? List.of() : List.copyOf(incidentes);
        tarefas = tarefas == null ? List.of() : List.copyOf(tarefas);
        idle = idle == null ? "" : idle;
        idleAgora = idleAgora == null ? "" : idleAgora;
    }

    /** Sem o modo de espera (quem ainda nao o informa). */
    public Foto(String bot, long ms, long ativa, String agora, String acao, String requisito, String objetivo,
            boolean pausado, String controle, long revisao, List<Tarefa> tarefas) {
        this(bot, ms, ativa, agora, acao, requisito, objetivo, pausado, controle, revisao, tarefas, "", "", List.of());
    }

    /** Uma tarefa. estado em minusculas (pendente, fazendo, pausada, bloqueada, aguardando, concluida). */
    public record Tarefa(long id, long pai, long esperaPor, String tipo, String item, String args, String estado,
            int prioridade, String autoridade, String solicitante, int feito, int alvo, String motivo,
            String progresso, boolean segurar, String porque) {
        public Tarefa {
            porque = porque == null ? "" : porque;
        }

        /** Sem o motivo de existir (tarefa pedida, nao acrescentada). */
        public Tarefa(long id, long pai, long esperaPor, String tipo, String item, String args, String estado,
                int prioridade, String autoridade, String solicitante, int feito, int alvo, String motivo,
                String progresso, boolean segurar) {
            this(id, pai, esperaPor, tipo, item, args, estado, prioridade, autoridade, solicitante, feito, alvo, motivo, progresso, segurar, "");
        }
    }
}
