package com.kxinha.claudecompanion.bot;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.memoria.Contestacao;
import com.kxinha.claudecompanion.memoria.Regras;
import com.kxinha.claudecompanion.portas.Armazem;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Game side of Regras and Contestacao: the simple rules it makes by itself, in a file the owner may edit, and the
 * one line it says when an order looks bad, with who turned out to be right. Neither refuses an order. Server thread.
 */
final class Licoes {
    static final String SEM_COMIDA = "sem-comida";
    private static final String LUTA = "luta";

    private final Bot b;
    private final Path arquivo;
    private final Contestacao contesta = new Contestacao();
    private Regras regras;
    /** The file as it was last read or written here: the owner may have changed it since. */
    private String noDisco;
    /** The rule was used for this task; the fight it spoke against, and what it said. */
    private long aplicouEm = -1, lutaEm = -1;
    private String lutaDita = "";

    Licoes(Bot b) {
        this.b = b;
        arquivo = b.server.getWorldPath(LevelResource.ROOT).resolve("claudecompanion").resolve("regras-" + b.id() + ".md");
    }

    private Regras regras() {
        String t = Acesso.texto(arquivo);
        if (regras == null || t != null && !t.equals(noDisco)) {
            regras = Regras.ler(t);
            noDisco = t;
        }
        return regras;
    }

    private void gravar() {
        String t = regras.md();
        if (t.equals(noDisco)) return;
        try {
            Armazem.gravarJa(arquivo, t, x -> true);
            noDisco = t;
        } catch (IOException e) {
            ClaudeCompanion.LOG.warn("Nao gravei as regras em {}", arquivo, e);
        }
    }

    private static String hoje() {
        return LocalDate.now().toString();
    }

    // ---- Rules

    private int fomeAoMorrer = 20;
    private boolean comidaAoMorrer;

    /** While the backpack is still there. */
    void antesDeMorrer(ServerPlayer p) {
        fomeAoMorrer = p.getFoodData().getFoodLevel();
        comidaAoMorrer = temComida(p);
    }

    /** It died hungry, with nothing to eat, so it could not heal: a clear cause. */
    void morreu(String causa, String onde) {
        if (lutaEm >= 0 && b.action != null && b.action.taskId == lutaEm) julgarLuta(true);
        if (fomeAoMorrer >= 18 || comidaAoMorrer || Cuidado.ACIDENTES.contains(causa)) return;
        int n = ++b.rec.mortesSemComida;
        b.manager.save();
        String nao = regras().criar(SEM_COMIDA, "Procurar comida antes de continuar longe de casa", "comida<1 fome<15", onde,
                "morri " + n + (n == 1 ? " vez" : " vezes") + " sem comida e com fome, sem poder me curar", n, hoje());
        ClaudeCompanion.LOG.info("REGRA {} casos={} {}", SEM_COMIDA, n, nao.isEmpty() ? "criada" : "nao mudou: " + nao);
        gravar();
    }

    private static boolean temComida(ServerPlayer p) {
        return Actions.Eat.bestFood(p, null, Actions.Eat.mayEatBad(p)) >= 0;
    }

    /** Does a rule say to get food now, before hunger itself does? */
    boolean pedeComida(ServerPlayer p, Task t) {
        int fome = p.getFoodData().getFoodLevel();
        if (fome > 14 || temComida(p)) return false; // the rule's own conditions, without reading the file each time
        var fatos = Map.of("comida", 0, "fome", fome, "vida", Math.round(p.getHealth()), "acao", t.tipo());
        return regras().aplicaveis(fatos).stream().anyMatch(r -> r.chave().equals(SEM_COMIDA));
    }

    /** It went for food because of the rule. */
    void aplicou(long raiz) {
        if (aplicouEm == raiz) return;
        aplicouEm = raiz;
        regras().aplicou(SEM_COMIDA, hoje());
        gravar();
    }

    // ---- Orders that look bad

    /** The owner asked for a fight with no good chance: one line with the numbers and another way; it goes all the same. */
    void contestaLuta(long tarefa, String ordem, Combate.Eu eu, List<Combate.Inimigo> l, double dpsEspada) {
        double dano = Combate.danoEsperado(eu, l);
        boolean comEspada = Combate.temChance(new Combate.Eu(20, Math.max(eu.dps(), dpsEspada), eu.armadura(), eu.escudo()), l);
        String linha = contesta.montar(new Contestacao.Caso(LUTA, ordem, "Tenho " + Math.round(eu.vida()) + " de vida e, contra " + l.size() + ", espero perder " + Math.round(Math.min(999, dano)),
                comEspada ? "Com espada de pedra e a vida cheia dá para ganhar" : "Se eu me esconder agora, saio por outro lado", "Vou lutar", 3, dano / Math.max(1, eu.vida())));
        ClaudeCompanion.LOG.info("CONTESTA_LUTA tarefa={} dano={} vida={} disse={}", tarefa, Math.round(dano), Math.round(eu.vida()), !linha.isEmpty());
        if (linha.isEmpty()) return;
        lutaEm = tarefa;
        lutaDita = "luta contra " + l.size() + " com " + Math.round(eu.vida()) + " de vida";
        b.say(linha);
    }

    /** A task somebody asked for ended well. */
    void terminou(long id) {
        if (id == lutaEm) julgarLuta(false);
        if (id != aplicouEm) return;
        aplicouEm = -1;
        regras().resultado(SEM_COMIDA, false); // coming back well does not prove it would have died
        gravar();
    }

    private void julgarLuta(boolean certo) {
        lutaEm = -1;
        contesta.julgar(LUTA, certo);
        regras().contestacao(hoje(), lutaDita, certo);
        gravar();
    }
}
