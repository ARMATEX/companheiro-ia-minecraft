package com.kxinha.claudecompanion.portas;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.Predicate;

/**
 * Port: where the companion keeps data. Each game version implements the world part with its own saved data
 * (26.1: SavedData + codec; 1.20.1: classic SavedData). Pure Java.
 */
public interface Armazem {
    /** Last value saved with the world for this key, or null. */
    String lerDoMundo(String chave);

    /** Kept in the world data; reaches the disk with the next world save (never ahead of the world). */
    void gravarComOMundo(String chave, String json);

    /**
     * Written right away (deaths, lessons): .tmp, keep the last readable copy as .bak, then swap in one step.
     * legivel tells whether the current file can be read (a damaged one does not overwrite the good .bak).
     */
    static void gravarJa(Path arquivo, String texto, Predicate<Path> legivel) throws IOException {
        Files.createDirectories(arquivo.getParent());
        Path tmp = arquivo.resolveSibling(arquivo.getFileName() + ".tmp");
        Files.writeString(tmp, texto, StandardCharsets.UTF_8);
        if (Files.exists(arquivo) && legivel.test(arquivo))
            Files.copy(arquivo, arquivo.resolveSibling(arquivo.getFileName() + ".bak"), StandardCopyOption.REPLACE_EXISTING);
        try {
            Files.move(tmp, arquivo, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, arquivo, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
