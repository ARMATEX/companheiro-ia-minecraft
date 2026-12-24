package com.kxinha.claudecompanion.vigia;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;

/**
 * P99 dos erros medidos em situação normal, com memória limitada.
 * O chamador só fornece amostras normais: enquanto houver desvio ou incidente
 * aberto no alvo, não deve alimentar esta estatística.
 */
public final class ToleranciaP99 {
    private final double inicial;
    private final double minimo;
    private final int minimoAmostras;
    private final int capacidade;
    private final ArrayDeque<Double> ordem;
    private final ArrayList<Double> ordenados;

    public ToleranciaP99(double inicial, double minimo, int minimoAmostras, int capacidade) {
        if (!Double.isFinite(inicial) || inicial < 0 || !Double.isFinite(minimo) || minimo <= 0
                || minimoAmostras < 1 || capacidade < minimoAmostras)
            throw new IllegalArgumentException("configuração de tolerância inválida");
        this.inicial = inicial;
        this.minimo = minimo;
        this.minimoAmostras = minimoAmostras;
        this.capacidade = capacidade;
        this.ordem = new ArrayDeque<>(capacidade);
        this.ordenados = new ArrayList<>(capacidade);
    }

    /** Registra o módulo do erro; só use quando o funcionamento era conhecido como normal. */
    public void registrarErroNormal(double erro) {
        if (!Double.isFinite(erro)) throw new IllegalArgumentException("erro deve ser finito");
        double absoluto = Math.abs(erro);
        if (ordem.size() == capacidade) {
            double antigo = ordem.removeFirst();
            int indice = Collections.binarySearch(ordenados, antigo);
            ordenados.remove(indice);
        }
        ordem.addLast(absoluto);
        int indice = Collections.binarySearch(ordenados, absoluto);
        ordenados.add(indice < 0 ? -indice - 1 : indice, absoluto);
    }

    /** Usa a configuração inicial até haver amostras suficientes; nunca devolve zero. */
    public double valor() {
        if (ordem.size() < minimoAmostras) return Math.max(minimo, inicial);
        int indice = (int) Math.ceil(0.99 * ordenados.size()) - 1;
        return Math.max(minimo, ordenados.get(indice));
    }

    public int amostras() {
        return ordem.size();
    }
}
