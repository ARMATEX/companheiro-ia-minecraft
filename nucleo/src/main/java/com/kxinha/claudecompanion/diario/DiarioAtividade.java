package com.kxinha.claudecompanion.diario;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Diario de atividade do companheiro: logica PURA (sem net.minecraft, Java 17, so Gson).
 * <p>
 * Quem emite chama {@link #registrar}: so poe o evento numa fila limitada (nunca bloqueia o tick; fila cheia = o
 * evento e contado como descartado). Uma thread de prioridade minima grava, por dia, {@code atividade-AAAA-MM-DD.jsonl}
 * (um JSON por linha, para maquinas) e {@code atividade-AAAA-MM-DD.txt} (uma frase por linha, para o), com
 * append, flush a cada 1 s e em {@link #flush()} (save do mundo). Passando do limite total da pasta, apaga os dias
 * mais antigos; se so o dia de hoje ja passa do limite, para de gravar ate o dia virar (conta como descartado).
 */
public final class DiarioAtividade implements AutoCloseable {
    public static final long LIMITE_PADRAO = 50L * 1024 * 1024;
    public static final int FILA = 8192;
    /** Eventos guardados na memoria para o painel e a analise (~ algumas horas de jogo). */
    public static final int MEMORIA = 20000;
    static final DateTimeFormatter HORA = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final java.util.Set<String> RESERVADOS = java.util.Set.of("t", "n", "ms", "tipo");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    /** Um acontecimento. n = numero de sequencia (crescente desde que o mundo abriu); campos em ordem de chegada. */
    public record Evento(long n, long ms, String tipo, Map<String, Object> campos) {
        public Evento(long ms, String tipo, Map<String, Object> campos) {
            this(0, ms, tipo, campos);
        }
        public Object get(String k) { return campos.get(k); }
        public String s(String k) {
            Object v = campos.get(k);
            return v == null ? "" : String.valueOf(v);
        }
    }

    private final Path pasta;
    private final long limite;
    private final Clock relogio;
    private final ZoneId zona;
    private final BlockingQueue<Object> fila = new ArrayBlockingQueue<>(FILA);
    private final ArrayDeque<Evento> recentes = new ArrayDeque<>();
    private final Thread escritor;
    private volatile boolean fechando;

    // Medidas (lidas por /claude log e pelos testes)
    private final AtomicLong seq = new AtomicLong();
    private final AtomicLong registrados = new AtomicLong();
    private final AtomicLong descartados = new AtomicLong();
    private final AtomicLong nanosRegistrar = new AtomicLong();
    private final AtomicLong maxNanosRegistrar = new AtomicLong();
    private final AtomicLong gravados = new AtomicLong();
    private final AtomicLong bytesGravados = new AtomicLong();
    private final AtomicLong apagados = new AtomicLong();

    // So a thread escritora mexe nestes
    private LocalDate dia;
    private Writer jsonl, txt;
    private long tamanhoPasta;
    private boolean cheioHoje;

    public DiarioAtividade(Path pasta) {
        this(pasta, LIMITE_PADRAO, Clock.systemDefaultZone());
    }

    public DiarioAtividade(Path pasta, long limiteBytes, Clock relogio) {
        this.pasta = pasta;
        this.limite = Math.max(1024, limiteBytes);
        this.relogio = relogio;
        this.zona = relogio.getZone();
        escritor = new Thread(this::laco, "claudecompanion-diario");
        escritor.setDaemon(true);
        escritor.setPriority(Thread.MIN_PRIORITY);
        escritor.start();
    }

    // Emissao (qualquer thread; barato)

    /** registrar("QUEBRA", "bloco", "minecraft:stone", "x", 1, ...). Pares chave, valor. */
    public void registrar(String tipo, Object... kv) {
        long t0 = System.nanoTime();
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        oferecer(new Evento(seq.incrementAndGet(), relogio.millis(), tipo, m), t0);
    }

    public void registrar(String tipo, Map<String, Object> campos) {
        long t0 = System.nanoTime();
        oferecer(new Evento(seq.incrementAndGet(), relogio.millis(), tipo, new LinkedHashMap<>(campos)), t0);
    }

    private void oferecer(Evento e, long t0) {
        if (fechando || !fila.offer(e)) descartados.incrementAndGet();
        else registrados.incrementAndGet();
        long d = System.nanoTime() - t0;
        nanosRegistrar.addAndGet(d);
        maxNanosRegistrar.accumulateAndGet(d, Math::max);
    }

    /** Grava o que esta na fila e espera ate 2 s (save do mundo, testes). */
    public boolean flush() {
        if (!escritor.isAlive()) return false;
        CountDownLatch l = new CountDownLatch(1);
        try {
            if (!fila.offer(l, 1, TimeUnit.SECONDS)) return false;
            return l.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void close() {
        flush();
        fechando = true;
        escritor.interrupt();
        try {
            escritor.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** As ultimas n que passam no filtro, a mais nova por ultimo (ja gravadas ou na memoria da escritora). */
    public List<Evento> ultimas(int n, Predicate<Evento> filtro) {
        List<Evento> r = new ArrayList<>();
        synchronized (recentes) {
            var it = recentes.descendingIterator();
            while (it.hasNext() && r.size() < n) {
                Evento e = it.next();
                if (filtro == null || filtro.test(e)) r.add(e);
            }
        }
        Collections.reverse(r);
        return r;
    }

    /** Os eventos com n maior que desde (ate max), em ordem. Para /api/atividade?desde=N. */
    public List<Evento> desde(long desde, int max) {
        List<Evento> r = new ArrayList<>();
        synchronized (recentes) {
            for (Evento e : recentes) {
                if (e.n() <= desde) continue;
                r.add(e);
                if (r.size() >= max) break;
            }
        }
        return r;
    }

    /** Todos os eventos na memoria (para a analise). */
    public List<Evento> todos() {
        synchronized (recentes) {
            return new ArrayList<>(recentes);
        }
    }

    public long registrados() { return registrados.get(); }
    public long descartados() { return descartados.get(); }
    public long gravados() { return gravados.get(); }
    public long bytesGravados() { return bytesGravados.get(); }
    public long diasApagados() { return apagados.get(); }
    /** Custo medio de registrar() na thread que emite, em nanossegundos. */
    public long custoMedioNs() {
        long n = registrados.get() + descartados.get();
        return n == 0 ? 0 : nanosRegistrar.get() / n;
    }
    public long custoMaxNs() { return maxNanosRegistrar.get(); }
    public Path pasta() { return pasta; }

    public String medidas() {
        return "eventos " + registrados() + ", gravados " + gravados() + ", descartados " + descartados() + ", "
                + (bytesGravados() / 1024) + " KB, custo medio " + (custoMedioNs() / 1000.0) + " us (max " + (custoMaxNs() / 1000) + " us)";
    }

    // Formato (puro, estatico, testavel)

    /** Uma linha JSON: {"t":"2026-12-22T10:00:00.123-03:00","tipo":"QUEBRA",...campos}. */
    public static String json(Evento e, ZoneId zona) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", ZonedDateTime.ofInstant(Instant.ofEpochMilli(e.ms()), zona).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        m.put("n", e.n());
        m.put("ms", e.ms());
        m.put("tipo", e.tipo());
        for (var c : e.campos().entrySet()) if (!RESERVADOS.contains(c.getKey())) m.put(c.getKey(), c.getValue());
        return GSON.toJson(m);
    }

    /** Uma linha legivel: "10:00:00 quebrou stone em 1 64 2 com wooden_pickaxe (passagem), tarefa #3". */
    public static String texto(Evento e, ZoneId zona) {
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(e.ms()), zona).format(HORA) + " " + Frases.longa(e);
    }

    public static String nomeArquivo(LocalDate d, String ext) {
        return "atividade-" + d + "." + ext;
    }

    // Thread escritora

    private void laco() {
        long ultimoFlush = System.nanoTime();
        try {
            tamanhoPasta = tamanho();
            while (true) {
                Object o;
                try {
                    o = fila.poll(250, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    if (fechando) break;
                    continue;
                }
                if (o instanceof Evento e) gravar(e);
                else if (o instanceof CountDownLatch l) {
                    Object x;
                    while ((x = fila.poll()) instanceof Evento e2) gravar(e2);
                    if (x != null) fila.offer(x); // outro pedido de flush: atende na proxima volta
                    descarregar();
                    ultimoFlush = System.nanoTime();
                    l.countDown();
                }
                if (System.nanoTime() - ultimoFlush >= 1_000_000_000L) {
                    descarregar();
                    ultimoFlush = System.nanoTime();
                }
            }
        } finally {
            Object x;
            while ((x = fila.poll()) != null) {
                if (x instanceof Evento e) gravar(e);
                else if (x instanceof CountDownLatch l) l.countDown();
            }
            descarregar();
            fecharArquivos();
        }
    }

    private void gravar(Evento e) {
        synchronized (recentes) {
            recentes.addLast(e);
            while (recentes.size() > MEMORIA) recentes.removeFirst();
        }
        LocalDate d = Instant.ofEpochMilli(e.ms()).atZone(zona).toLocalDate();
        try {
            if (!d.equals(dia)) virarDia(d);
            if (cheioHoje) {
                descartados.incrementAndGet();
                return;
            }
            String j = json(e, zona) + "\n";
            String t = texto(e, zona) + "\n";
            jsonl.write(j);
            txt.write(t);
            long b = j.getBytes(StandardCharsets.UTF_8).length + t.getBytes(StandardCharsets.UTF_8).length;
            bytesGravados.addAndGet(b);
            tamanhoPasta += b;
            gravados.incrementAndGet();
            if (tamanhoPasta > limite) {
                descarregar();
                limpar();
            }
        } catch (IOException ex) {
            descartados.incrementAndGet();
        }
    }

    private void virarDia(LocalDate d) throws IOException {
        fecharArquivos();
        Files.createDirectories(pasta);
        dia = d;
        cheioHoje = false;
        jsonl = abrir(nomeArquivo(d, "jsonl"));
        txt = abrir(nomeArquivo(d, "txt"));
        limpar();
    }

    private Writer abrir(String nome) throws IOException {
        return new BufferedWriter(Files.newBufferedWriter(pasta.resolve(nome), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE), 1 << 16);
    }

    /** Apaga os dias mais antigos (os dois arquivos juntos) ate caber; hoje nunca e apagado. */
    private void limpar() {
        try {
            TreeMap<String, List<Path>> porDia = new TreeMap<>();
            long total = 0;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(pasta, "atividade-*.*")) {
                for (Path p : ds) {
                    String n = p.getFileName().toString();
                    if (!n.endsWith(".jsonl") && !n.endsWith(".txt")) continue;
                    String data = n.substring("atividade-".length(), n.lastIndexOf('.'));
                    porDia.computeIfAbsent(data, k -> new ArrayList<>()).add(p);
                    total += Files.size(p);
                }
            }
            String hoje = dia == null ? "" : dia.toString();
            while (total > limite && !porDia.isEmpty() && !porDia.firstKey().equals(hoje)) {
                for (Path p : porDia.pollFirstEntry().getValue()) {
                    long s = Files.size(p);
                    Files.deleteIfExists(p);
                    total -= s;
                }
                apagados.incrementAndGet();
            }
            tamanhoPasta = total;
            if (total > limite) cheioHoje = true;
        } catch (IOException ignored) {
            // pasta sumiu ou sem permissao: tenta de novo no proximo limite
        }
    }

    private long tamanho() {
        long t = 0;
        if (!Files.isDirectory(pasta)) return 0;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(pasta, "atividade-*.*")) {
            for (Path p : ds) t += Files.size(p);
        } catch (IOException ignored) {
        }
        return t;
    }

    private void descarregar() {
        try {
            if (jsonl != null) jsonl.flush();
            if (txt != null) txt.flush();
        } catch (IOException ignored) {
        }
    }

    private void fecharArquivos() {
        try {
            if (jsonl != null) jsonl.close();
            if (txt != null) txt.close();
        } catch (IOException ignored) {
        }
        jsonl = txt = null;
    }
}
