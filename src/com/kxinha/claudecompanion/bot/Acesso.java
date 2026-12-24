package com.kxinha.claudecompanion.bot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.memoria.Permissoes;
import com.kxinha.claudecompanion.portas.Armazem;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Who may give this bot orders: the rules are in Permissoes, this keeps them in the world folder, written at
 * once (a crash must not bring a permission back). Changed only by the owner's command, on the server thread, so nothing
 * can change between a check and what is done in that same tick.
 */
final class Acesso {
    private final Bot b;
    private final Path arquivo;
    private final Permissoes p;

    Acesso(Bot b) {
        this.b = b;
        arquivo = b.server.getWorldPath(LevelResource.ROOT).resolve("claudecompanion").resolve("permissoes-" + b.id() + ".json");
        p = Permissoes.ler(b.rec.owner, texto(arquivo));
    }

    /** Null when it is not there or cannot be read. */
    static String texto(Path f) {
        try {
            return Files.exists(f) ? Files.readString(f, StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            ClaudeCompanion.LOG.warn("Nao li {}", f, e);
            return null;
        }
    }

    Permissoes.Nivel nivel(UUID quem) {
        return p.nivel(quem);
    }

    boolean podePedir(UUID quem) {
        return p.pode(quem, Permissoes.Acao.DAR_TAREFA);
    }

    Permissoes.Selo selo(UUID quem) {
        return p.selar(quem);
    }

    /** Is what this task was asked for with still good? Asked when it comes in, when the world opens and right before each tick of it. */
    boolean vale(Task t) {
        return p.vale(new Permissoes.Selo(t.solicitante(), t.autoridade(), t.epoca), Permissoes.Acao.DAR_TAREFA);
    }

    boolean controle(UUID quem, String frase, boolean paradoPeloDono, boolean tarefaDele) {
        return p.controle(quem, frase, paradoPeloDono, tarefaDele);
    }

    /** /claude permitir, confiar or proibir name. What to answer. */
    String comando(ServerPlayer quem, String cmd, String nome) {
        if (nome.isBlank()) return "Use /claude " + cmd + " <jogador>.";
        ServerPlayer on = b.server.getPlayerList().getPlayerByName(nome);
        if (on != null && BotManager.isBot(on.getUUID())) return nome + " é um companheiro, não um jogador.";
        UUID alvo = on != null ? on.getUUID() : p.registrado(nome);
        if (alvo == null) return "Não achei " + nome + ". A pessoa precisa estar no mundo, ou já ter recebido uma permissão antes.";
        var novo = switch (cmd) {
            case "permitir" -> Permissoes.Nivel.AJUDANTE;
            case "confiar" -> Permissoes.Nivel.CONFIANCA;
            default -> Permissoes.Nivel.NENHUM;
        };
        var r = p.definir(Permissoes.Origem.COMANDO, quem.getUUID(), alvo, on != null ? on.getGameProfile().name() : nome, novo, System.currentTimeMillis());
        if (!r.ok()) return "Não mudei: " + r.motivo() + ".";
        int caiu = 0;
        boolean parou = r.invalidouPendentes() && b.tasks.paradoPor(alvo);
        if (r.invalidouPendentes()) {
            caiu = b.tasks.revogar(alvo);
            b.session.esquecer(alvo);
        }
        ClaudeCompanion.LOG.info("PERMISSAO jogador={} nivel={} canceladas={}", alvo, novo, caiu);
        String feito = switch (novo) {
            case AJUDANTE -> nome + " agora pode me pedir tarefas simples e itens livres. As suas vêm antes.";
            case CONFIANCA -> nome + " agora manda quase como você: não muda objetivo, notas nem permissões, e não desfaz um 'pare' seu.";
            default -> nome + " não pode mais me pedir nada.";
        } + (caiu > 0 ? " Cancelei " + caiu + (caiu == 1 ? " tarefa que pediu antes." : " tarefas que pediu antes.") : "")
                + (parou ? " Estou parado porque " + nome + " mandou; diga 'continue' para eu voltar." : "");
        try {
            Armazem.gravarJa(arquivo, p.json(), x -> true);
        } catch (IOException e) {
            ClaudeCompanion.LOG.warn("Nao gravei as permissoes em {}", arquivo, e);
            return feito + " ATENÇÃO: não consegui gravar isso no disco; ao fechar o mundo volta ao que era.";
        }
        return feito;
    }
}
