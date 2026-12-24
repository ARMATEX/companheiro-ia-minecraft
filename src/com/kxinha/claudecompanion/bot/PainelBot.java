package com.kxinha.claudecompanion.bot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.JsonObject;
import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.Config;
import com.kxinha.claudecompanion.painel.Foto;
import com.kxinha.claudecompanion.painel.PainelWeb;

import net.minecraft.server.MinecraftServer;

/**
 * Cola 26.1 do painel de DESENVOLVEDOR (pagina web local, nada na tela do jogo). Desligado por padrao: liga com
 * devPainel=true no config. A cada segundo copia a fila de cada bot numa {@link Foto} (server thread); a thread HTTP
 * do {@link PainelWeb} so le a ultima foto. /claude painel mostra o link ao dono.
 */
final class PainelBot {
    private PainelBot() {}

    private static final Map<String, Foto> FOTOS = new ConcurrentHashMap<>();
    private static volatile PainelWeb web;
    private static final Map<String, String> REQUISITO = new ConcurrentHashMap<>();
    private static final Map<String, Integer> PROX_REQ = new ConcurrentHashMap<>();
    /** Custo da foto no tick (ns somados, vezes). */
    static long custoNs, vezes, custoMaxNs;

    /** Mundo abriu: sobe o servidor se devPainel=true; deixa painel.html ao lado dos logs (visualizador offline). */
    static void iniciar(MinecraftServer server) {
        parar();
        String html = html();
        PainelWeb.erros = e -> ClaudeCompanion.LOG.warn("PAINEL_DEV erro interno", e);
        Path logs = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("claudecompanion").resolve("logs");
        if (Atividade.diario() != null) try { // visualizador offline ao lado dos logs (so se o diario estiver ligado)
            Files.createDirectories(logs);
            Files.writeString(logs.resolve("painel.html"), html, StandardCharsets.UTF_8);
        } catch (IOException e) {
            ClaudeCompanion.LOG.debug("painel.html not written", e);
        }
        if (!Config.devPainel) return;
        subir(html, "config");
    }

    /**
     * /claude painel com devPainel=false: liga o servidor so nesta sessao (nao grava no config; fecha com o mundo).
     * Devolve o servidor, ou null se a porta nao abriu.
     */
    static PainelWeb ligarNaSessao() {
        if (web == null) subir(html(), "sessao");
        return web;
    }

    private static void subir(String html, String porque) {
        try {
            web = new PainelWeb(Config.devPainelPorta, () -> List.copyOf(FOTOS.values()), Atividade::diario, html);
            ClaudeCompanion.LOG.info("PAINEL_DEV ligado ({}) em {} (so 127.0.0.1, somente leitura)", porque, web.url());
        } catch (IOException | RuntimeException e) {
            ClaudeCompanion.LOG.warn("PAINEL_DEV nao abriu na porta {}: {}", Config.devPainelPorta, e.toString());
        }
    }

    static void parar() {
        PainelWeb w = web;
        web = null;
        if (w != null) {
            ClaudeCompanion.LOG.info("PAINEL_DEV fechado: {}; foto no tick: {}", w.medidas(), medidas());
            w.close();
        }
        FOTOS.clear();
    }

    static PainelWeb web() {
        return web;
    }

    static String medidas() {
        return vezes == 0 ? "sem fotos" : vezes + " fotos, media " + custoNs / vezes / 1000 + " us, max " + custoMaxNs / 1000 + " us";
    }

    /** Uma vez por segundo, por bot. Server thread. */
    static void tick(Bot b) {
        Atividade.observar(b, b.player());
        if (web == null) return;
        long t0 = System.nanoTime();
        FOTOS.put(b.name(), foto(b));
        long d = System.nanoTime() - t0;
        custoNs += d;
        vezes++;
        custoMaxNs = Math.max(custoMaxNs, d);
    }

    static void sair(Bot b) {
        FOTOS.remove(b.name());
    }

    static Foto foto(Bot b) {
        List<Foto.Tarefa> ts = new ArrayList<>();
        for (Task t : b.tasks.list()) ts.add(tarefa(b, t));
        Task ativa = b.tasks.currentTask();
        Action a = b.action;
        boolean viva = a != null && !a.done();
        String n = b.name();
        if (b.tickCount >= PROX_REQ.getOrDefault(n, 0)) { // requisitos leem a mochila e o mundo: 1x a cada 5 s
            PROX_REQ.put(n, b.tickCount + 100);
            Requisitos.Avaliacao r = b.tasks.requisitos();
            REQUISITO.put(n, r == null || r.abertos().isEmpty() ? "" : String.join(", ", r.abertos()));
        }
        String controle = b.tasks.hasControl() ? b.tasks.controlName().toLowerCase(Locale.ROOT).replace('_', ' ') : "";
        return new Foto(n, System.currentTimeMillis(), ativa == null ? 0 : ativa.id(), viva ? a.status : "", viva ? a.kind : "",
                REQUISITO.getOrDefault(n, ""), b.rec.goalActive ? b.rec.goal : "", b.tasks.paradoAgora(), controle, b.tasks.revision(), ts,
                b.idle.descrever(b, b.player()), b.idle.agora(b, b.player()), b.olheiro.resumo());
    }

    private static Foto.Tarefa tarefa(Bot b, Task t) {
        JsonObject a = t.argumentos();
        String it = str(a, "item");
        if (it.isEmpty()) it = str(a, "block");
        if (it.isEmpty()) it = str(a, "target");
        int alvo = num(a, "count");
        if (alvo == 0) alvo = num(a, "qtd");
        if (alvo == 0) alvo = num(a, "quantidade");
        String quem = b.rec.owner.equals(t.solicitante()) ? b.rec.ownerName : t.solicitante().toString().substring(0, 8);
        return new Foto.Tarefa(t.id(), t.pai(), t.esperaPor(), t.tipo(), it, a.toString(), t.estado().name().toLowerCase(Locale.ROOT),
                t.prioridade(), t.autoridade().name(), quem, t.feitoTotal(), alvo, t.motivo(), t.progresso(), t.segurar(), str(a, "porque"));
    }

    static String html() {
        try (InputStream in = PainelWeb.class.getResourceAsStream("painel.html")) {
            return in == null ? "<!doctype html><title>painel</title><p>painel.html faltando no jar</p>" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "<!doctype html><p>" + e + "</p>";
        }
    }

    private static String str(JsonObject o, String k) {
        try {
            return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static int num(JsonObject o, String k) {
        try {
            return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsInt() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
