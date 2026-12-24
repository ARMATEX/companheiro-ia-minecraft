package com.kxinha.claudecompanion.memoria;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.kxinha.claudecompanion.bot.Task;

/**
 * Quem pode mandar no companheiro. Vale a identidade da conta (UUID), nunca o nome. Na dúvida, nega.
 *
 * <p>Cada ordem leva um {@link Selo}: quem pediu, com que autoridade e em que época. Retirar ou baixar a permissão muda
 * a época, e tudo que foi pedido antes deixa de valer, mesmo que a permissão volte depois. O selo é conferido de novo
 * logo antes de agir. Sincronizado: a IA pergunta de outra thread.
 */
public final class Permissoes {
    public enum Nivel {
        NENHUM(null), AJUDANTE(Task.Authority.HELPER), CONFIANCA(Task.Authority.TRUSTED), DONO(Task.Authority.HOST);

        /** Autoridade das tarefas deste nível; null quando não pode dar tarefas. */
        public final Task.Authority autoridade;

        Nivel(Task.Authority autoridade) {
            this.autoridade = autoridade;
        }

        /** SYSTEM não é ninguém: não dá permissão. */
        static Nivel de(Task.Authority a) {
            for (Nivel n : values()) if (a != null && n.autoridade == a) return n;
            return NENHUM;
        }
    }

    /** O que se quer fazer e o nível mínimo. */
    public enum Acao {
        CONVERSAR(Nivel.NENHUM), DAR_TAREFA(Nivel.AJUDANTE), USAR_BAU(Nivel.AJUDANTE), ENTREGAR_ITENS(Nivel.AJUDANTE),
        QUEBRAR_OU_COLOCAR(Nivel.AJUDANTE), ATACAR_CRIATURA(Nivel.AJUDANTE), INTERROMPER_DONO(Nivel.CONFIANCA),
        ACIMA_DA_SOBREVIVENCIA(Nivel.CONFIANCA), ATACAR_JOGADOR(Nivel.DONO), OBJETIVO_E_CONFIGURACAO(Nivel.DONO),
        CONCEDER(Nivel.DONO);

        final Nivel minimo;

        Acao(Nivel minimo) {
            this.minimo = minimo;
        }
    }

    /** De onde veio o texto. Só fala e comando de uma conta podem mandar; o resto é pista, seja quem for o autor. */
    public enum Origem { COMANDO, CHAT, IA, PLACA, LIVRO, MOD, REGRAS }

    /** Prova de quem pediu, guardada junto da ordem. */
    public record Selo(UUID quem, Task.Authority autoridade, long epoca) {}

    public record Resultado(boolean ok, String motivo, boolean invalidouPendentes) {}

    private static final class Ficha {
        String nome = "";
        Nivel nivel = Nivel.NENHUM;
        long epoca;
    }

    /** Prioridade mais urgente que um ajudante consegue pedir. */
    public static final int PRIORIDADE_AJUDANTE = 3;

    private final UUID dono;
    private final Map<UUID, Ficha> fichas = new TreeMap<>();

    public Permissoes(UUID dono) {
        this.dono = Objects.requireNonNull(dono, "dono");
    }

    public synchronized Nivel nivel(UUID quem) {
        if (quem == null) return Nivel.NENHUM;
        if (dono.equals(quem)) return Nivel.DONO;
        Ficha f = fichas.get(quem);
        return f == null ? Nivel.NENHUM : f.nivel;
    }

    /** Nível de um texto que chegou: placa, livro, mod e a própria IA nunca têm nenhum, nem escritos pelo dono. */
    public Nivel nivel(Origem origem, UUID quem) {
        return origem == Origem.CHAT || origem == Origem.COMANDO ? nivel(quem) : Nivel.NENHUM;
    }

    public boolean pode(UUID quem, Acao acao) {
        return acao != null && nivel(quem).compareTo(acao.minimo) >= 0;
    }

    /**
     * Permitir (AJUDANTE), confiar (CONFIANCA) ou proibir (NENHUM). Só o dono, e só por comando: chat, IA, placa, livro e
     * regra nunca concedem. invalidouPendentes: há pedidos antigos a cancelar com {@link #tarefasDe}.
     */
    public synchronized Resultado definir(Origem origem, UUID solicitante, UUID alvo, String nome, Nivel novo, long agoraMs) {
        if (origem != Origem.COMANDO || !pode(solicitante, Acao.CONCEDER))
            return new Resultado(false, "só o dono, por comando, muda permissões", false);
        if (alvo == null || novo == null) return new Resultado(false, "jogador ou nível desconhecido", false);
        if (alvo.equals(dono)) return new Resultado(false, "o dono já manda em tudo", false);
        if (novo == Nivel.DONO) return new Resultado(false, "só existe um dono", false);
        Ficha f = fichas.computeIfAbsent(alvo, k -> new Ficha());
        boolean baixou = novo.compareTo(f.nivel) < 0;
        // A época vem do relógio para não repetir uma antiga, mesmo se o arquivo se perder.
        if (baixou || f.epoca == 0) f.epoca = Math.max(f.epoca + 1, agoraMs);
        f.nivel = novo;
        if (nome != null && !nome.isBlank()) f.nome = Pista.limpar(nome, 40);
        return new Resultado(true, "", baixou);
    }

    /** Conta já registrada com este nome, para proibir quem está fora do mundo. Null se nenhuma ou mais de uma. */
    public synchronized UUID registrado(String nome) {
        UUID achou = null;
        for (var e : fichas.entrySet()) {
            if (nome == null || !e.getValue().nome.equalsIgnoreCase(nome.strip())) continue;
            if (achou != null) return null;
            achou = e.getKey();
        }
        return achou;
    }

    // ---- Ordens

    /** Selo para uma ordem de agora, ou null se ele não pode dar tarefas. */
    public synchronized Selo selar(UUID quem) {
        Nivel n = nivel(quem);
        if (n.autoridade == null) return null;
        return new Selo(quem, n.autoridade, n == Nivel.DONO ? 0 : fichas.get(quem).epoca);
    }

    /**
     * Chamar logo antes de abrir, mover, quebrar, atacar ou entregar, e quando a resposta da IA chega. Vale o menor entre
     * o nível de quando pediu e o de agora: subir de nível não aumenta a ordem antiga.
     */
    public synchronized boolean vale(Selo s, Acao acao) {
        if (s == null || s.quem() == null || acao == null) return false;
        Nivel era = Nivel.de(s.autoridade()), agora = nivel(s.quem());
        if (era == Nivel.NENHUM || agora == Nivel.NENHUM) return false;
        if ((era == Nivel.DONO) != dono.equals(s.quem())) return false;
        if (era != Nivel.DONO && fichas.get(s.quem()).epoca != s.epoca()) return false;
        Nivel menor = era.compareTo(agora) < 0 ? era : agora;
        return menor.compareTo(acao.minimo) >= 0;
    }

    /** Prioridade com que a tarefa entra. Mudar depois é do dono e não muda a autoridade (6.8). */
    public static int prioridade(Task.Authority a, int pedida) {
        int p = Math.max(0, Math.min(5, pedida));
        return a == Task.Authority.HOST || a == Task.Authority.TRUSTED ? p : Math.max(PRIORIDADE_AJUDANTE, p);
    }

    /**
     * Pode usar esta frase curta agora? paradoPeloDono: foi o dono quem mandou parar, esperar, vir ou seguir, e só ele
     * desfaz. tarefaDele: a tarefa em andamento foi pedida por quem fala; o ajudante só mexe nela.
     */
    public boolean controle(UUID quem, String frase, boolean paradoPeloDono, boolean tarefaDele) {
        Nivel n = nivel(quem);
        if (n == Nivel.DONO) return true;
        if (paradoPeloDono || frase == null) return false;
        if (frase.equals("continue mesmo assim")) return false; // passar por cima do risco é só do dono
        if (n == Nivel.CONFIANCA) return true;
        return n == Nivel.AJUDANTE && tarefaDele && Set.of("pare", "continue", "troca").contains(frase);
    }

    /** Tudo que cai quando a permissão dele cai: as tarefas que pediu e todas as filhas delas, em qualquer profundidade. */
    public static List<Task> tarefasDe(UUID quem, List<Task> lista) {
        Set<Long> ids = new HashSet<>();
        List<Task> out = new ArrayList<>();
        for (boolean mudou = true; mudou; ) {
            mudou = false;
            for (Task t : lista) {
                if (out.contains(t) || !t.solicitante().equals(quem) && !(t.pai() != 0 && ids.contains(t.pai()))) continue;
                out.add(t);
                ids.add(t.id());
                mudou = true;
            }
        }
        return out;
    }

    // ---- Arquivo (gravar na hora: uma revogação não pode se perder numa queda)

    public synchronized String json() {
        JsonObject o = new JsonObject(), js = new JsonObject();
        o.addProperty("versao", 1);
        o.addProperty("dono", dono.toString());
        fichas.forEach((id, f) -> {
            JsonObject j = new JsonObject();
            j.addProperty("nome", f.nome);
            j.addProperty("nivel", f.nivel.name());
            j.addProperty("epoca", f.epoca);
            js.add(id.toString(), j);
        });
        o.add("jogadores", js);
        return o.toString();
    }

    /** Arquivo estragado, de outro dono ou com nível impossível: ninguém tem permissão. Nunca lança. */
    public static Permissoes ler(UUID dono, String json) {
        Permissoes p = new Permissoes(dono);
        if (json == null || json.isBlank()) return p;
        try {
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            if (o.get("versao").getAsInt() != 1 || !dono.toString().equals(o.get("dono").getAsString())) return p;
            for (var e : o.getAsJsonObject("jogadores").entrySet()) {
                JsonObject j = e.getValue().getAsJsonObject();
                UUID id = UUID.fromString(e.getKey());
                Ficha f = new Ficha();
                f.nome = Pista.limpar(j.get("nome").getAsString(), 40);
                f.nivel = Nivel.valueOf(j.get("nivel").getAsString());
                f.epoca = j.get("epoca").getAsLong();
                if (f.nivel == Nivel.DONO || f.epoca <= 0 || id.equals(dono)) return new Permissoes(dono);
                p.fichas.put(id, f);
            }
            return p;
        } catch (RuntimeException e) {
            return new Permissoes(dono);
        }
    }
}
