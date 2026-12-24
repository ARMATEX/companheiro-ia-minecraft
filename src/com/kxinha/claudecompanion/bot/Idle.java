package com.kxinha.claudecompanion.bot;

import java.util.Locale;
import java.util.UUID;

import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.Config;
import com.kxinha.claudecompanion.idle.ModoIdle;
import com.kxinha.claudecompanion.idle.ModoIdle.Decisao;
import com.kxinha.claudecompanion.idle.ModoIdle.Modo;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/**
 * Cola 26.1 do modo de espera (idle): monta a entrada da regra pura {@link ModoIdle}, executa a decisao fora da fila
 * de tarefas (como o follow ocioso de antes) e trata o comando /claude idle, as frases exatas "modo ..." e a
 * ferramenta set_idle. Um por bot. Server thread, salvo onde dito.
 */
final class Idle {
    private Actions.Follow seguir;
    private Actions.GoTo ir;
    private Actions.UseBlock cama;
    /** a fundicao que esta cozinhando (relida a cada meio segundo) e a ida ate ela. */
    private Actions.Smelt processo;
    private int processoLido = Integer.MIN_VALUE / 2, tentarDeNovo;
    private boolean deitei;
    private boolean indoAoProcesso, chamadoNaEspera, avisouFornalha;
    private int falhasProcesso;
    private String ultimoControle = "";
    private boolean caminhoFalhou, esperaAtirador;
    private boolean avisouSemCasa, avisouDimensao;
    private long chamadaFimMs = Long.MIN_VALUE / 2;
    private boolean controleAntes;
    private Decisao ultima = Decisao.NADA;

    Modo modo(Bot b) {
        Modo m = Modo.de(b.rec.idleModo);
        return m == null ? Modo.SEGUIR : m;
    }

    /** Guarda-costas so quando esta de fato seguindo o dono ocioso no modo guarda. */
    boolean guardando(Bot b) {
        return modo(b) == Modo.GUARDA && ultima == Decisao.SEGUIR_DONO;
    }

    /** Esquece o que estava fazendo no idle (modo, ponto ou follow mudou). */
    void reset() {
        seguir = null;
        ir = null;
        cama = null;
        caminhoFalhou = false;
        avisouSemCasa = false;
        avisouDimensao = false;
    }

    /** Todo tick: nota o fim de um vem ca/me segue (janela de VOLTA_MS antes de voltar ao posto/casa). */
    void observar(Bot b) {
        levantar(b);
        boolean c = b.tasks.hasControl();
        if (controleAntes && !c) chamadaFimMs = System.currentTimeMillis();
        if (c) ultimoControle = b.tasks.controlName();
        if (processo(b) == null) {
            chamadoNaEspera = avisouFornalha = false;
            falhasProcesso = 0;
        } else if (chamadoNaEspera && !c && b.tasks.esperaParadaHa() * 50L >= ModoIdle.VOLTA_MS) {
            // Longe demais: o chunk dela descarregou e nada vai ficar pronto. Volta para ela retomar.
            chamadoNaEspera = false;
            ClaudeCompanion.LOG.info("ESPERA_PROCESSO fornalha parada ha {} s, deixo o dono e volto", b.tasks.esperaParadaHa() / 20);
        } else if (c && (ultimoControle.equals("COME") || ultimoControle.equals("FOLLOW"))) chamadoNaEspera = true;
        controleAntes = c;
    }

    /** O ponto do modo: posto do ficar; casa marcada, senao a casa construida, senao a cama. null se nenhum. */
    BotManager.Place ponto(Bot b, ServerPlayer p) {
        BotManager.Record r = b.rec;
        Modo m = modo(b);
        if (m == Modo.FICAR && !r.postoDim.isEmpty()) return place("posto", r.postoDim, r.postoX, r.postoY, r.postoZ);
        if (m != Modo.CASA) return null;
        if (!r.casaDim.isEmpty()) return place("casa", r.casaDim, r.casaX, r.casaY, r.casaZ);
        BotManager.Place pl = p == null ? null : b.nearestPlace(p, "home");
        if (pl == null && p != null) pl = b.nearestPlace(p, "bed");
        return pl;
    }

    private static BotManager.Place place(String kind, String dim, int x, int y, int z) {
        BotManager.Place pl = new BotManager.Place();
        pl.kind = kind;
        pl.dim = dim;
        pl.x = x;
        pl.y = y;
        pl.z = z;
        return pl;
    }

    /** Parado pela fornalha, sem outra acao. */
    boolean esperando() {
        return ultima == Decisao.ESPERAR_PROCESSO;
    }

    private Actions.Smelt processo(Bot b) {
        if (b.tickCount - processoLido >= 10 || b.tickCount < processoLido) {
            processoLido = b.tickCount;
            processo = b.tasks.esperandoProcesso();
        }
        return processo;
    }

    /** Perto da fornalha que cozinha: anda ate alcanca-la e fica. A tarefa de fundir recolhe quando ficar pronto. */
    private void esperarProcesso(Bot b, ServerPlayer p) {
        Actions.Smelt sm = processo(b);
        if (sm == null || sm.fornalha() == null) return;
        BlockPos f = sm.fornalha();
        if (!indoAoProcesso) {
            if (Posto.usa(p, f)) {
                if (b.nav.state() == Nav.St.WORKING) b.nav.stop(p);
                return;
            }
            if (b.tickCount < tentarDeNovo) return;
            b.nav.go(Posto.ate(new World(p.level()), f), true);
            indoAoProcesso = true;
        }
        Nav.St st = b.nav.tick(p);
        if (st == Nav.St.WORKING) return;
        indoAoProcesso = false;
        if (st == Nav.St.FAILED) {
            // Sem caminho: 3 tentativas a cada 10 s, depois avisa o dono uma vez e tenta so a cada minuto.
            boolean muitas = ++falhasProcesso >= 3;
            tentarDeNovo = b.tickCount + (muitas ? 1200 : 200);
            ClaudeCompanion.LOG.info("ESPERA_PROCESSO caminho ate a fornalha {} falhou ({}), vez {}", Actions.fmt(f), b.nav.error, falhasProcesso);
            if (muitas && !avisouFornalha) {
                avisouFornalha = true;
                avisar(b, "Não consigo voltar até a fornalha em " + Actions.fmt(f) + ". Fico tentando de vez em quando.");
            }
        }
        b.nav.stop(p);
    }

    Decisao decidir(Bot b, ServerPlayer p) {
        BotManager.Record r = b.rec;
        long now = System.currentTimeMillis();
        long turn = b.session.turnStartedAt();
        BotManager.Place pt = ponto(b, p);
        String dim = p == null ? "" : p.level().dimension().identifier().toString();
        boolean naDim = pt != null && pt.dim.equals(dim);
        double dist = pt == null || p == null ? 0 : Math.sqrt(p.distanceToSqr(pt.x + 0.5, pt.y, pt.z + 0.5));
        var e = new ModoIdle.Entrada(modo(b), b.tasks.paused(), b.tasks.hasControl(), r.goalActive && !r.goal.isBlank(), r.follow,
                turn != 0 && b.lastOwnActionMs() >= turn, now - b.lastOwnActionMs(), b.tasks.idle(), turn != 0,
                now - chamadaFimMs, pt != null, naDim, dist, r.idleRaio, caminhoFalhou,
                p != null && processo(b) != null, chamadoNaEspera);
        return ModoIdle.decidir(e);
    }

    /** Fim do brain() sem acao: executa a decisao. */
    void tick(Bot b, ServerPlayer p) {
        Decisao d = decidir(b, p);
        Decisao antes = ultima;
        ultima = d;
        if (d != Decisao.SEGUIR_DONO) seguir = null;
        if (d != Decisao.IR_PARA_PONTO) ir = null;
        if (d != Decisao.FICAR) cama = null;
        if (d != antes) {
            if (antes == Decisao.ESPERAR_PROCESSO || d == Decisao.ESPERAR_PROCESSO) b.nav.stop(p);
            indoAoProcesso = false;
            tentarDeNovo = 0;
        }
        switch (d) {
            case SEGUIR_DONO -> {
                if (modo(b) == Modo.CASA && ponto(b, p) == null && !avisouSemCasa) {
                    avisouSemCasa = true;
                    avisar(b, "Modo casa sem casa: marque com /claude idle casa definir (ou eu uso a casa que construí ou a minha cama). Até lá, sigo você.");
                }
                if (seguir == null) seguir = new Actions.Follow(b.rec.owner, Config.botFollowDistance);
                seguir.tick(b, p);
            }
            case IR_PARA_PONTO -> {
                BotManager.Place pt = ponto(b, p);
                if (pt == null) return;
                if (b.viver.vigiado(new Vec3(pt.x + 0.5, pt.y, pt.z + 0.5))) { // quem atira esta la: espera ele sair
                    if (!esperaAtirador) ClaudeCompanion.LOG.info("IDLE_ESPERA {}: quem atira esta perto de {} {} {}", modo(b).nome(), pt.x, pt.y, pt.z);
                    esperaAtirador = true;
                    if (ir != null) ir.cleanup(b, p);
                    ir = null;
                    if (b.nav.state() == Nav.St.WORKING) b.nav.stop(p);
                    return;
                }
                esperaAtirador = false;
                if (ir == null) {
                    ir = new Actions.GoTo(new Vec3(pt.x + 0.5, pt.y, pt.z + 0.5), null, Math.max(1.5, ModoIdle.raio(b.rec.idleRaio) - 1.0));
                    ClaudeCompanion.LOG.info("IDLE_INDO {} para {} {} {} {}", modo(b).nome(), pt.dim, pt.x, pt.y, pt.z);
                }
                ir.tick(b, p);
                if (ir.done()) {
                    ir.cleanup(b, p);
                    if (ir.failed) {
                        caminhoFalhou = true; // avisa uma vez e fica, ate o modo ou o ponto mudar
                        ClaudeCompanion.LOG.info("IDLE_CAMINHO_FALHOU {} motivo={}", modo(b).nome(), ir.result());
                        Atividade.ev("IDLE_CAMINHO_FALHOU", "bot", b.name(), "modo", modo(b).nome(), "motivo", ir.result());
                        avisar(b, "Não consegui chegar " + (modo(b) == Modo.CASA ? "em casa" : "ao meu posto") + " (" + ir.result() + "). Fico aqui até você mudar o modo ou o lugar.");
                    }
                    ir = null;
                }
            }
            case FICAR -> {
                BotManager.Place pt = ponto(b, p);
                if (modo(b) == Modo.CASA && pt != null && p != null && !pt.dim.equals(p.level().dimension().identifier().toString()) && !avisouDimensao) {
                    avisouDimensao = true;
                    avisar(b, "Minha casa está em outra dimensão (" + pt.dim + "); não atravesso portal sozinho. Fico aqui.");
                }
                deitarSeODonoDorme(b, p, pt);
                if (cama == null && b.nav.state() == Nav.St.WORKING) b.nav.stop(p);
            }
            case ESPERAR_PROCESSO -> esperarProcesso(b, p);
            default -> {
                if (b.nav.state() == Nav.St.WORKING) b.nav.stop(p);
            }
        }
        if (antes != d && d != Decisao.NADA) ClaudeCompanion.LOG.debug("idle {} -> {}", antes, d);
    }

    private static BotManager.Place camaDaCasa(Bot b, ServerPlayer p, BotManager.Place casa) {
        BotManager.Place bed = b.nearestPlace(p, "bed");
        if (bed == null || !bed.dim.equals(casa.dim)) return null;
        double d = Math.sqrt(new BlockPos(bed.x, bed.y, bed.z).distSqr(new BlockPos(casa.x, casa.y, casa.z)));
        return d > ModoIdle.raio(b.rec.idleRaio) + 2 ? null : bed;
    }

    /**
     * Com o dono dormindo: ele ainda vai deitar na cama da casa, entao o cochilo (sair do mundo) espera um pouco.
     * Falso assim que a tentativa falhou, ou se ha tarefa, turno da IA, objetivo, pausa ou controle.
     */
    boolean vaiDeitar(Bot b, ServerPlayer p) {
        BotManager.Record r = b.rec;
        ServerPlayer o = b.owner();
        if (modo(b) != Modo.CASA || o == null || !o.isSleeping() || cama != null && cama.done()) return false;
        if (!b.idle() || !b.tasks.idle() || b.tasks.paused() || b.tasks.hasControl() || b.session.turnStartedAt() != 0
                || !r.follow || r.goalActive && !r.goal.isBlank()) return false;
        BotManager.Place casa = ponto(b, p);
        return casa != null && casa.dim.equals(p.level().dimension().identifier().toString())
                && Math.sqrt(p.distanceToSqr(casa.x + 0.5, casa.y, casa.z + 0.5)) <= ModoIdle.raio(r.idleRaio) + 2 && camaDaCasa(b, p, casa) != null;
    }

    /** Deitou por causa do dono: levanta quando o dono levanta, ou quando ha algo para fazer. */
    private void levantar(Bot b) {
        if (!deitei) return;
        ServerPlayer p = b.player();
        ServerPlayer o = b.owner();
        if (p != null && p.isSleeping()) {
            if (o != null && o.isSleeping() && b.idle() && !b.tasks.hasControl()) return;
            p.stopSleepInBed(false, true);
            ClaudeCompanion.LOG.info("IDLE_LEVANTOU");
        }
        deitei = false;
    }

    /** Modo casa, a noite: se o dono dorme e ha uma cama lembrada dentro do raio da casa, deita (o cochilo de sempre continua). */
    private void deitarSeODonoDorme(Bot b, ServerPlayer p, BotManager.Place casa) {
        if (modo(b) != Modo.CASA || casa == null || p == null || p.isSleeping()) {
            cama = null;
            return;
        }
        ServerPlayer o = b.owner();
        if (o == null || !o.isSleeping()) {
            cama = null;
            return;
        }
        if (cama == null) {
            BotManager.Place bed = camaDaCasa(b, p, casa);
            if (bed == null) return;
            cama = new Actions.UseBlock(new BlockPos(bed.x, bed.y, bed.z), null);
            ClaudeCompanion.LOG.info("IDLE_CAMA {} {} {}", bed.x, bed.y, bed.z);
        }
        if (cama.done()) return; // uma tentativa por noite
        cama.tick(b, p);
        if (cama.done()) {
            cama.cleanup(b, p);
            deitei = !cama.failed && p.isSleeping();
            if (cama.failed) ClaudeCompanion.LOG.info("IDLE_CAMA_FALHOU {}", cama.result());
        }
    }

    /** Para a IA e para o painel: "casa (12 64 -30, raio 6)". */
    String descrever(Bot b, ServerPlayer p) {
        BotManager.Place pt = ponto(b, p);
        String onde = pt == null ? "" : pt.x + " " + pt.y + " " + pt.z + (p != null && pt.dim.equals(p.level().dimension().identifier().toString()) ? "" : " em " + pt.dim);
        String s = ModoIdle.descrever(modo(b), onde, b.rec.idleRaio);
        if (modo(b) == Modo.CASA && pt != null && !"casa".equals(pt.kind)) s += " [" + (pt.kind.equals("home") ? "casa construída" : "cama") + "]";
        return s;
    }

    /** O que o idle esta fazendo agora, em poucas palavras (painel). */
    String agora(Bot b, ServerPlayer p) {
        return switch (ultima) {
            case SEGUIR_DONO -> modo(b) == Modo.GUARDA ? "guardando " + b.rec.ownerName : "seguindo " + b.rec.ownerName;
            case IR_PARA_PONTO -> {
                BotManager.Place pt = ponto(b, p);
                yield "indo " + (modo(b) == Modo.CASA ? "para casa" : "para o posto") + (pt == null || p == null ? "" : ", " + Math.round(Math.sqrt(p.distanceToSqr(pt.x, pt.y, pt.z))) + " blocos");
            }
            case FICAR -> caminhoFalhou ? "parado (caminho falhou)" : cama != null ? "deitando na cama" : "parado " + (modo(b) == Modo.CASA ? "em casa" : "no posto");
            case ESPERAR_PROCESSO -> {
                Actions.Smelt sm = p == null ? null : b.tasks.esperandoProcesso();
                var f = sm == null ? null : sm.processo(p);
                yield sm == null ? "" : f == null ? "voltando para a fornalha" : com.kxinha.claudecompanion.idle.EsperaProcesso.frase(f);
            }
            default -> "";
        };
    }

    // Mudancas (comando, frase exata, ferramenta da IA)

    /** Troca o modo. via = comando|frase|ia. Grava no bots.json, registra no diario e no log. */
    String definir(Bot b, Modo m, Integer raio, String via, UUID quem) {
        ServerPlayer p = b.player();
        BotManager.Record r = b.rec;
        String de = descrever(b, p);
        r.idleModo = m.nome();
        if (raio != null) r.idleRaio = ModoIdle.raio(raio);
        if (m == Modo.FICAR && p != null) { // o posto e onde ele esta agora
            r.postoDim = p.level().dimension().identifier().toString();
            BlockPos bp = p.blockPosition();
            r.postoX = bp.getX();
            r.postoY = bp.getY();
            r.postoZ = bp.getZ();
        }
        reset();
        b.manager.save();
        String para = descrever(b, p);
        registrar(b, de, para, via, quem);
        String extra = switch (m) {
            case SEGUIR -> "quando não tiver nada para fazer, sigo você.";
            case GUARDA -> "quando não tiver nada para fazer, sigo você e luto com os monstros perto de você.";
            case FICAR -> "quando não tiver nada para fazer, fico aqui (raio " + ModoIdle.raio(r.idleRaio) + ").";
            case CASA -> ponto(b, p) == null ? "mas ainda não tenho casa: marque com /claude idle casa definir. Até lá, sigo você."
                    : "quando não tiver nada para fazer, vou para casa (" + descrever(b, p) + ")." + avisoDistancia(b, p);
        };
        return "Modo " + m.nome() + ": " + extra + (r.goalActive && !r.goal.isBlank() ? " (Com o objetivo ativo, eu sigo o objetivo primeiro.)" : "");
    }

    /** /claude idle casa definir [bot]: a casa e onde o dono esta (ou onde o bot esta). */
    String definirCasa(Bot b, ServerPlayer dono, boolean ondeOBot, String via) {
        ServerPlayer p = b.player();
        ServerPlayer ref = ondeOBot ? p : dono;
        if (ref == null) return ondeOBot ? b.name() + " não está no mundo." : "Você precisa estar no mundo.";
        String de = descrever(b, p);
        BotManager.Record r = b.rec;
        r.casaDim = ref.level().dimension().identifier().toString();
        BlockPos bp = ref.blockPosition();
        r.casaX = bp.getX();
        r.casaY = bp.getY();
        r.casaZ = bp.getZ();
        reset();
        b.manager.save();
        registrar(b, de, "casa definida " + r.casaX + " " + r.casaY + " " + r.casaZ + " " + r.casaDim, via, dono == null ? null : dono.getUUID());
        return "Casa marcada em " + r.casaX + " " + r.casaY + " " + r.casaZ + "." + (modo(b) == Modo.CASA ? "" : " Use /claude idle casa para eu ir para lá quando estiver sem tarefa.")
                + avisoDistancia(b, p);
    }

    String raio(Bot b, int n, UUID quem) {
        String de = descrever(b, b.player());
        b.rec.idleRaio = ModoIdle.raio(n);
        reset();
        b.manager.save();
        registrar(b, de, descrever(b, b.player()), "comando", quem);
        return "Raio do modo de espera: " + b.rec.idleRaio + " blocos.";
    }

    String mostrar(Bot b) {
        ServerPlayer p = b.player();
        String ag = agora(b, p);
        return "Modo de espera: " + descrever(b, p) + (ag.isEmpty() ? "" : "; agora: " + ag) + ". Mude com /claude idle <seguir|ficar|casa|guarda> [raio N]"
                + " ou /claude idle casa definir [bot].";
    }

    private String avisoDistancia(Bot b, ServerPlayer p) {
        BotManager.Place pt = ponto(b, p);
        ServerPlayer o = b.owner();
        if (pt == null || o == null || !pt.dim.equals(o.level().dimension().identifier().toString())) return "";
        double d = Math.sqrt(o.distanceToSqr(pt.x, pt.y, pt.z));
        return d > ModoIdle.AVISO_DISTANCIA ? " Atenção: a casa está a " + Math.round(d) + " blocos de você; sozinho lá eu mantenho aqueles chunks carregados e o caminho pode falhar." : "";
    }

    private void registrar(Bot b, String de, String para, String via, UUID quem) {
        ClaudeCompanion.LOG.info("IDLE_MODO de={} para={} via={} por={}", de, para, via, quem);
        Atividade.ev("IDLE", "bot", b.name(), "de", de, "para", para, "via", via, "por", quem == null ? "" : quem.toString());
    }

    private static void avisar(Bot b, String texto) {
        ServerPlayer o = b.owner();
        if (o != null) o.sendSystemMessage(Component.literal("[" + b.name() + "] " + texto));
    }

    static Integer raioDe(String[] a, int i) {
        for (int k = i; k + 1 < a.length; k++)
            if (a[k].toLowerCase(Locale.ROOT).equals("raio")) try {
                return Integer.parseInt(a[k + 1]);
            } catch (NumberFormatException e) {
                return null;
            }
        return null;
    }
}
