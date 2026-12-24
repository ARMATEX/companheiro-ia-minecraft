package com.kxinha.claudecompanion.memoria;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * regras.md: regras simples que ele cria sozinho e o usuário pode editar, travar ou apagar. No máximo 10 valem ao mesmo
 * tempo. Uma regra só pesa na escolha dele: não dá permissão, não recusa ordem e não é instrução para a IA.
 *
 * <p>Sem mudança do mod, o arquivo volta byte a byte; com mudança, só o que mudou é reescrito. A última linha (comentário)
 * lembra as regras que já existiram: chave que está lá e não tem mais bloco foi apagada pelo usuário.
 */
public final class Regras {
    public static final int MAX_ATIVAS = 10;
    static final int MAX_CONTESTACOES = 50;

    public enum Situacao { ATIVA, AFROUXADA, RETIRADA }

    public static final class Regra {
        private String chave = "", texto = "", quando = "", origem = "", prova = "", data = "", motivo = "", ultimoUso = "";
        /** Linhas que o usuário escreveu dentro do bloco. */
        private String notas = "";
        private int dados, aplicada, ajudou, voltouBem;
        private Situacao situacao = Situacao.ATIVA;
        /** Como o usuário escreveu: só vazio ou "não" destrava. */
        private String trava = "não";
        /** Como está no arquivo; null quando o mod mudou. */
        private String cru;

        public String chave() { return chave; }
        /** Limpo, para mostrar ou mandar à IA; no arquivo fica como o usuário escreveu. */
        public String texto() { return campo(texto); }
        public Situacao situacao() { return situacao; }
        public boolean travada() { return !trava.isEmpty() && !trava.equalsIgnoreCase("não") && !trava.equalsIgnoreCase("nao"); }
        public int aplicada() { return aplicada; }
        public int ajudou() { return ajudou; }

        private String md() {
            if (cru != null) return cru;
            return "## Regra: " + texto + "\n- chave: " + chave + "\n- quando: " + quando + "\n- origem: " + origem
                    + "\n- prova: " + prova + " (dados: " + dados + ")"
                    + "\n- uso: aplicada " + aplicada + ", ajudou " + ajudou + ", voltou bem " + voltouBem + (ultimoUso.isEmpty() ? "" : ", última " + ultimoUso)
                    + "\n- situação: " + situacao.name().toLowerCase(Locale.ROOT) + (data.isEmpty() && motivo.isEmpty() ? "" : ", " + data) + (motivo.isEmpty() ? "" : ", " + motivo)
                    + "\n- travada: " + trava + "\n" + notas + "\n";
        }
    }

    private static final String INICIO = "# Regras do companheiro\n\nEle cria estas regras sozinho. Você pode editar, apagar ou travar (travada: sim).\n"
            + "Só valem as de situação \"ativa\", até " + MAX_ATIVAS + ".\n\n";
    private static final String CONTESTACOES = "## Contestações";
    private static final Set<String> CAMPOS = Set.of("chave", "quando", "origem", "prova", "uso", "situação", "travada");
    /** Linha que o mod escreveu; as outras da seção são do usuário. */
    private static final Pattern JULGADA = Pattern.compile("- \\S+, (ele|você) estava certo: .*");
    private static final Pattern MEMORIA = Pattern.compile("(?m)^<!-- companheiro: (.*) -->\\n?");
    private static final Pattern BLOCO = Pattern.compile("(?m)^## ");
    private static final Pattern USO = Pattern.compile("aplicada (\\d{1,9}), ajudou (\\d{1,9}), voltou bem (\\d{1,9})(?:, última (\\S+))?");
    private static final Pattern DADOS = Pattern.compile("^(.*) \\(dados: (\\d{1,9})\\)$");
    private static final Pattern CONDICAO = Pattern.compile("([a-z_]+)([<>=])([a-z0-9_.:]+)");
    private static final Pattern NUMERO = Pattern.compile("\\d{1,9}(\\.\\d{1,4})?");

    private String inicio = INICIO;
    /** Regra, ou texto solto (seção que o  escreveu), na ordem do arquivo. */
    private final List<Object> partes = new ArrayList<>();
    private String contestacoes = "";
    /** Quantos dados cada regra tinha: das vivas e das apagadas pelo usuário. */
    private final Map<String, Integer> conhecidas = new TreeMap<>();
    /** O arquivo como foi lido, enquanto o mod não mudar nada. */
    private String lido;

    // ---- Arquivo

    public static Regras ler(String md) {
        Regras r = new Regras();
        if (md == null || md.isBlank()) return r;
        r.lido = md;
        String s = md.replace("\r\n", "\n");
        Matcher m = MEMORIA.matcher(s);
        if (m.find()) {
            for (String par : m.group(1).split(" ")) {
                int i = par.lastIndexOf('=');
                if (i > 0 && par.substring(i + 1).matches("\\d{1,9}")) r.conhecidas.put(par.substring(0, i), Integer.parseInt(par.substring(i + 1)));
            }
            s = s.substring(0, m.start()) + s.substring(m.end());
        }
        List<Integer> cortes = new ArrayList<>();
        Matcher b = BLOCO.matcher(s);
        while (b.find()) cortes.add(b.start());
        r.inicio = cortes.isEmpty() ? s : s.substring(0, cortes.get(0));
        for (int i = 0; i < cortes.size(); i++) {
            String bloco = s.substring(cortes.get(i), i + 1 < cortes.size() ? cortes.get(i + 1) : s.length());
            if (bloco.startsWith(CONTESTACOES)) {
                r.contestacoes = junta(r.contestacoes, bloco);
                continue;
            }
            Regra g = regra(bloco);
            // Chave repetida: vale a primeira, a outra fica como texto.
            r.partes.add(g == null || r.achar(g.chave) != null ? bloco : g);
        }
        return r;
    }

    /** Null quando não é uma regra legível: fica no arquivo como texto, sem valer. */
    private static Regra regra(String bloco) {
        if (!bloco.startsWith("## Regra: ")) return null;
        Regra g = new Regra();
        g.cru = bloco;
        String[] l = bloco.split("\n");
        g.texto = l[0].substring("## Regra: ".length()).strip();
        boolean temSituacao = false;
        Set<String> vistos = new HashSet<>();
        for (int n = 1; n < l.length; n++) {
            String linha = l[n];
            int i = linha.indexOf(':');
            String v = linha.substring(i + 1).strip();
            String nome = linha.startsWith("- ") && i > 2 ? linha.substring(2, i).strip() : "";
            // Campo repetido: não dá para saber qual vale, nem reescrever sem perder um.
            if (CAMPOS.contains(nome) && !vistos.add(nome)) return null;
            switch (nome) {
                case "chave" -> g.chave = v;
                case "quando" -> g.quando = v;
                case "origem" -> g.origem = v;
                case "prova" -> {
                    Matcher m = DADOS.matcher(v);
                    boolean tem = m.matches();
                    g.prova = tem ? m.group(1) : v;
                    if (tem) g.dados = Integer.parseInt(m.group(2));
                }
                case "uso" -> {
                    Matcher m = USO.matcher(v);
                    if (!m.matches()) return null; // zerar a contagem dele em silêncio seria pior
                    g.aplicada = Integer.parseInt(m.group(1));
                    g.ajudou = Integer.parseInt(m.group(2));
                    g.voltouBem = Integer.parseInt(m.group(3));
                    g.ultimoUso = m.group(4) == null ? "" : m.group(4);
                }
                case "situação" -> {
                    String[] p = v.split(", ?", 3);
                    for (Situacao s : Situacao.values()) if (s.name().equalsIgnoreCase(p[0].strip())) {
                        g.situacao = s;
                        temSituacao = true;
                    }
                    g.data = p.length > 1 ? p[1] : "";
                    g.motivo = p.length > 2 ? p[2] : "";
                }
                case "travada" -> g.trava = v;
                default -> g.notas += linha.isBlank() ? "" : linha + "\n";
            }
        }
        return temSituacao && !g.chave.isEmpty() && g.chave.equals(chave(g.chave)) && condicoes(g.quando) != null ? g : null;
    }

    /** Gravar com Armazem.gravarJa. */
    public String md() {
        if (lido != null) return lido;
        String s = inicio;
        for (Object p : partes) s = junta(s, p instanceof Regra g ? g.md() : (String) p);
        s = junta(s, contestacoes);
        Map<String, Integer> todas = new TreeMap<>(conhecidas);
        for (Regra g : todas()) todas.put(g.chave, g.dados);
        if (todas.isEmpty()) return s;
        StringBuilder b = new StringBuilder("<!-- companheiro:");
        todas.forEach((k, v) -> b.append(' ').append(k).append('=').append(v));
        return junta(s, b.append(" -->\n").toString());
    }

    /** Um bloco sempre começa em linha nova, mesmo que o usuário tenha tirado a última quebra. */
    private static String junta(String a, String b) {
        return a + (a.isEmpty() || b.isEmpty() || a.endsWith("\n") ? "" : "\n") + b;
    }

    // ---- Uso

    public List<Regra> todas() {
        List<Regra> l = new ArrayList<>();
        for (Object p : partes) if (p instanceof Regra g) l.add(g);
        return l;
    }

    private Regra achar(String chave) {
        return todas().stream().filter(g -> g.chave.equals(chave)).findFirst().orElse(null);
    }

    private static final Comparator<Regra> MENOS_UTIL = Comparator.comparingInt((Regra g) -> g.ajudou)
            .thenComparing(g -> g.ultimoUso.isEmpty() ? g.data : g.ultimoUso);

    /** As que valem: até 10, primeiro as travadas e as mais úteis (o  pode ter ativado mais à mão). */
    public List<Regra> ativas() {
        return todas().stream().filter(g -> g.situacao == Situacao.ATIVA)
                .sorted(Comparator.comparing((Regra g) -> !g.travada()).thenComparing(MENOS_UTIL.reversed())).limit(MAX_ATIVAS).toList();
    }

    /**
     * Cria ou reforça uma regra. quando: condições separadas por espaço, todas exigidas ("acao=descer vida&lt;14
     * comida&lt;1"). dados: quantos casos sustentam a prova. Devolve por que não criou, ou vazio. Regra apagada pelo
     * usuário, retirada ou afrouxada só volta com mais dados do que tinha; a travada não muda.
     */
    public String criar(String nome, String texto, String quando, String origem, String prova, int dados, String hoje) {
        String chave = chave(nome);
        if (chave.isEmpty() || dados < 1 || condicoes(quando) == null) return "regra incompleta";
        Regra g = achar(chave);
        if (g != null && g.travada()) return "travada pelo usuário";
        if (g != null && g.dados >= dados) return "sem fato novo";
        // Um erro de digitação do usuário não é o mesmo que apagar: a regra dele, talvez travada, ainda está ali.
        if (g == null && ilegivel(chave)) return "há regra ilegível no arquivo";
        if (g == null && conhecidas.getOrDefault(chave, 0) >= dados) return "apagada pelo usuário, sem fato novo";
        if (g == null || g.situacao != Situacao.ATIVA) {
            if (vivas().stream().filter(Regra::travada).count() >= MAX_ATIVAS) return "as " + MAX_ATIVAS + " ativas estão travadas";
            // Pode haver mais de 10 marcadas à mão: abre vaga até caber.
            for (List<Regra> vivas = vivas(); vivas.size() >= MAX_ATIVAS; vivas = vivas())
                vivas.stream().filter(x -> !x.travada()).min(MENOS_UTIL)
                        .ifPresent(sai -> situacao(sai, Situacao.RETIRADA, hoje, "menos útil, deu lugar a " + chave));
        }
        if (g == null) {
            g = new Regra();
            g.chave = chave;
            partes.add(g);
        }
        g.texto = campo(texto);
        g.quando = String.join(" ", quando.strip().split("\\s+")); // uma linha: quebrada, perderia condições ao reler
        g.origem = campo(origem);
        g.prova = campo(prova);
        g.dados = dados;
        situacao(g, Situacao.ATIVA, hoje, "");
        return "";
    }

    /** Há um bloco que parece regra e não se lê, e esta chave está nele ou sumiu das legíveis. */
    private boolean ilegivel(String chave) {
        return partes.stream().filter(p -> p instanceof String).map(p -> (String) p)
                .filter(t -> t.startsWith("## Regra") || t.contains("\n- chave:"))
                .anyMatch(t -> conhecidas.containsKey(chave) || t.lines().anyMatch(l -> l.startsWith("- chave:") && chave(l.substring(8)).equals(chave)));
    }

    private List<Regra> vivas() {
        return todas().stream().filter(x -> x.situacao == Situacao.ATIVA).toList();
    }

    /** As ativas cujas condições são todas verdade agora. Fato que falta não satisfaz a condição. */
    public List<Regra> aplicaveis(Map<String, ?> fatos) {
        return ativas().stream().filter(g -> condicoes(g.quando).stream().allMatch(c -> verdade(c, fatos.get(c[0])))).toList();
    }

    /** Foi levada em conta. O que aconteceu depois é outro registro. */
    public void aplicou(String chave, String hoje) {
        Regra g = mudar(chave);
        if (g == null) return;
        g.aplicada++;
        g.ultimoUso = campo(hoje).replace(' ', '-');
    }

    /** ajudou: há prova (o perigo previsto apareceu e ele escapou). Voltar bem, sozinho, não prova que morreria. */
    public void resultado(String chave, boolean ajudou) {
        Regra g = mudar(chave);
        if (g == null) return;
        if (ajudou) g.ajudou++;
        else g.voltouBem++;
    }

    /** Conferida no histórico: se proibiria 3 ou mais viagens boas, e mais que o dobro das ruins, afrouxa. */
    public boolean conferir(String chave, int boasProibidas, int ruinsEvitadas, String hoje) {
        Regra g = achar(chave);
        if (g == null || g.travada() || g.situacao != Situacao.ATIVA || boasProibidas < 3 || boasProibidas <= 2 * ruinsEvitadas) return false;
        situacao(g, Situacao.AFROUXADA, hoje, "proibiria " + boasProibidas + " viagens boas e evitaria " + ruinsEvitadas + " ruins");
        return true;
    }

    /** Quem estava certo numa contestação. Guarda as últimas 50; o que o usuário escreveu na seção não conta nem sai. */
    public void contestacao(String hoje, String texto, boolean eleEstavaCerto) {
        String nova = "- " + campo(hoje).replace(' ', '-') + ", " + (eleEstavaCerto ? "ele estava certo" : "você estava certo") + ": " + campo(texto) + "\n";
        List<String> l = new ArrayList<>(junta(contestacoes.isEmpty() ? CONTESTACOES : contestacoes, nova).lines().toList());
        long sobra = l.stream().filter(x -> JULGADA.matcher(x).matches()).count() - MAX_CONTESTACOES;
        for (int i = 0; i < l.size() && sobra > 0; ) {
            if (JULGADA.matcher(l.get(i)).matches()) {
                l.remove(i);
                sobra--;
            } else i++;
        }
        contestacoes = String.join("\n", l) + "\n";
        lido = null;
    }

    private Regra mudar(String chave) {
        Regra g = achar(chave);
        if (g == null) return null;
        g.cru = null;
        lido = null;
        return g;
    }

    private void situacao(Regra g, Situacao s, String hoje, String motivo) {
        g.situacao = s;
        g.data = campo(hoje);
        g.motivo = motivo;
        g.cru = null;
        lido = null;
    }

    private static String chave(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
    }

    /** Nome de mob ou de jogador pode entrar aqui: uma linha só, sem marca que crie campo, título ou comentário. */
    private static String campo(String s) {
        return Pista.limpar(s, 160);
    }

    /** Null quando alguma condição não se entende: a regra não vale. */
    private static List<String[]> condicoes(String quando) {
        if (quando == null || quando.isBlank()) return null;
        List<String[]> l = new ArrayList<>();
        for (String c : quando.strip().split("\\s+")) {
            Matcher m = CONDICAO.matcher(c);
            if (!m.matches() || !m.group(2).equals("=") && !NUMERO.matcher(m.group(3)).matches()) return null;
            l.add(new String[]{m.group(1), m.group(2), m.group(3)});
        }
        return l;
    }

    private static boolean verdade(String[] c, Object fato) {
        if (fato == null) return false;
        if (!(fato instanceof Number n)) return c[1].equals("=") && c[2].equals(fato.toString());
        if (!NUMERO.matcher(c[2]).matches()) return false;
        double a = n.doubleValue(), b = Double.parseDouble(c[2]);
        return c[1].equals("<") ? a < b : c[1].equals(">") ? a > b : a == b;
    }
}
