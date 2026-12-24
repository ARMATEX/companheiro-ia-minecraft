package com.kxinha.claudecompanion.painel;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.kxinha.claudecompanion.diario.DiarioAtividade;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Painel de desenvolvedor: servidor HTTP local, SOMENTE LEITURA, em thread propria. Puro (Java 17, jdk.httpserver,
 * sem net.minecraft). Escuta so em 127.0.0.1; toda rota exige o token aleatorio (?t=... ou cabecalho X-Token);
 * Host precisa ser 127.0.0.1/localhost (contra DNS rebinding); so GET/HEAD.
 * <pre>
 *   /                    a pagina (painel.html)
 *   /api/tarefas         fotos das filas de todos os bots
 *   /api/atividade?desde=N&amp;max=M   eventos do diario com n &gt; N
 *   /api/analise?desde=ms&amp;ate=ms&amp;estados=a,b   analise geral
 *   /api/medidas         custo do painel e do diario
 * </pre>
 */
public final class PainelWeb implements AutoCloseable {
    public static final int PORTA_PADRAO = 25599;
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeSpecialFloatingPointValues().create();

    private final int porta;
    private final String token;
    private final Supplier<List<Foto>> fotos;
    private final Supplier<DiarioAtividade> diario;
    private final byte[] html;
    private final HttpServer srv;
    private final ExecutorService exec;
    private final AtomicLong pedidos = new AtomicLong(), negados = new AtomicLong(), nanos = new AtomicLong();

    public PainelWeb(int porta, Supplier<List<Foto>> fotos, Supplier<DiarioAtividade> diario, String html) throws IOException {
        this(porta, novoToken(), fotos, diario, html);
    }

    public PainelWeb(int porta, String token, Supplier<List<Foto>> fotos, Supplier<DiarioAtividade> diario, String html) throws IOException {
        this.token = token;
        this.fotos = fotos;
        this.diario = diario;
        this.html = html.getBytes(StandardCharsets.UTF_8);
        // 127.0.0.1 explicito: getLoopbackAddress() pode ser ::1 (IPv6) e o link 127.0.0.1 seria recusado.
        srv = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[] { 127, 0, 0, 1 }), porta), 16);
        this.porta = srv.getAddress().getPort();
        exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "claudecompanion-painel-web");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        srv.setExecutor(exec);
        srv.createContext("/", this::tratar);
        srv.start();
    }

    /** Onde vao os erros internos (a cola liga no log do jogo). */
    public static volatile java.util.function.Consumer<Throwable> erros = e -> { };

    /** Comparacao em tempo constante (nao revela quantos caracteres acertou). */
    boolean tokenOk(String tk) {
        if (tk == null) return false;
        return java.security.MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), tk.getBytes(StandardCharsets.UTF_8));
    }

    public static String novoToken() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    public int porta() { return porta; }
    public String token() { return token; }
    public String url() { return "http://127.0.0.1:" + porta + "/?t=" + token; }

    public String medidas() {
        long n = pedidos.get();
        return "pedidos " + n + ", negados " + negados.get() + ", custo medio " + (n == 0 ? 0 : nanos.get() / n / 1000) + " us por pedido (thread propria)";
    }

    @Override
    public void close() {
        srv.stop(0);
        exec.shutdownNow();
    }

    private void tratar(HttpExchange x) throws IOException {
        long t0 = System.nanoTime();
        try {
            String m = x.getRequestMethod();
            if (!m.equals("GET") && !m.equals("HEAD")) {
                responder(x, 405, "text/plain", "somente leitura");
                return;
            }
            String host = x.getRequestHeaders().getFirst("Host");
            if (host == null || !(host.equals("127.0.0.1:" + porta) || host.equals("localhost:" + porta))) {
                negados.incrementAndGet();
                responder(x, 403, "text/plain", "host");
                return;
            }
            URI u = x.getRequestURI();
            Map<String, String> q = query(u.getRawQuery());
            String tk = q.getOrDefault("t", x.getRequestHeaders().getFirst("X-Token"));
            if (!tokenOk(tk)) {
                negados.incrementAndGet();
                responder(x, 403, "text/plain", "token");
                return;
            }
            switch (u.getPath()) {
                case "/", "/index.html", "/painel.html" -> responder(x, 200, "text/html; charset=utf-8", html);
                case "/api/tarefas" -> json(x, tarefas());
                case "/api/atividade" -> json(x, atividade(longo(q.get("desde"), 0), (int) Math.min(5000, longo(q.get("max"), 2000))));
                case "/api/analise" -> json(x, analise(q, System.currentTimeMillis()));
                case "/api/medidas" -> {
                    JsonObject o = new JsonObject();
                    o.addProperty("painel", medidas());
                    DiarioAtividade d = diario.get();
                    o.addProperty("diario", d == null ? "fechado" : d.medidas());
                    json(x, o);
                }
                default -> responder(x, 404, "text/plain", "nao existe");
            }
        } catch (RuntimeException e) {
            // Sem detalhe para o navegador; o detalhe vai para o log do jogo.
            erros.accept(e);
            responder(x, 500, "text/plain", "erro interno (veja o log do jogo)");
        } finally {
            pedidos.incrementAndGet();
            nanos.addAndGet(System.nanoTime() - t0);
            x.close();
        }
    }

    // As respostas (publicas para os testes, sem HTTP)

    public Map<String, Object> tarefas() {
        Map<String, Object> r = new HashMap<>();
        r.put("ms", System.currentTimeMillis());
        r.put("bots", fotos.get());
        return r;
    }

    public Map<String, Object> atividade(long desde, int max) {
        DiarioAtividade d = diario.get();
        Map<String, Object> r = new HashMap<>();
        List<DiarioAtividade.Evento> l = d == null ? List.of() : d.desde(desde, max);
        List<Map<String, Object>> evs = new java.util.ArrayList<>();
        for (DiarioAtividade.Evento e : l) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("n", e.n());
            m.put("ms", e.ms());
            m.put("tipo", e.tipo());
            e.campos().forEach(m::putIfAbsent);
            evs.add(m);
        }
        r.put("eventos", evs);
        r.put("ultimo", l.isEmpty() ? desde : l.get(l.size() - 1).n());
        return r;
    }

    public Analise.Resultado analise(Map<String, String> q, long agora) {
        DiarioAtividade d = diario.get();
        Set<String> est = new java.util.HashSet<>();
        String e = q.getOrDefault("estados", "");
        if (!e.isBlank()) for (String s : e.split(",")) if (!s.isBlank()) est.add(s.trim().toLowerCase(java.util.Locale.ROOT));
        Analise.Filtro f = new Analise.Filtro(longo(q.get("desde"), 0), longo(q.get("ate"), 0), est);
        return Analise.analisar(d == null ? List.of() : d.todos(), agora, f);
    }

    private static void json(HttpExchange x, Object o) throws IOException {
        responder(x, 200, "application/json; charset=utf-8", GSON.toJson(o));
    }

    private static void responder(HttpExchange x, int code, String tipo, String corpo) throws IOException {
        responder(x, code, tipo, corpo.getBytes(StandardCharsets.UTF_8));
    }

    private static void responder(HttpExchange x, int code, String tipo, byte[] corpo) throws IOException {
        var h = x.getResponseHeaders();
        h.set("Content-Type", tipo);
        h.set("Cache-Control", "no-store");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Referrer-Policy", "no-referrer");
        h.set("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src data:");
        boolean head = x.getRequestMethod().equals("HEAD");
        x.sendResponseHeaders(code, head ? -1 : corpo.length);
        if (!head) try (OutputStream os = x.getResponseBody()) {
            os.write(corpo);
        }
    }

    static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null) return m;
        for (String p : raw.split("&")) {
            int i = p.indexOf('=');
            String k = java.net.URLDecoder.decode(i < 0 ? p : p.substring(0, i), StandardCharsets.UTF_8);
            String v = i < 0 ? "" : java.net.URLDecoder.decode(p.substring(i + 1), StandardCharsets.UTF_8);
            m.put(k, v);
        }
        return m;
    }

    static long longo(String s, long padrao) {
        try {
            return s == null || s.isBlank() ? padrao : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return padrao;
        }
    }
}
