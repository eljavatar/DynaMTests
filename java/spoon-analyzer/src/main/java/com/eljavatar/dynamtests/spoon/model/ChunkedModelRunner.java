package com.eljavatar.dynamtests.spoon.model;

import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.FileEntry;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ejecucion por bloques para repositorios grandes.
 *
 * <p>Un unico modelo de Spoon con decenas de miles de archivos consume mucha
 * memoria. Con {@code --chunk-size > 0} el repositorio se analiza en bloques
 * independientes y los resultados se fusionan por ruta de archivo. La fusion es
 * segura porque los indices globales ({@code InheritanceIndexer}) se recalculan
 * despues sobre el conjunto completo.</p>
 */
public final class ChunkedModelRunner {

    /** Analiza un bloque de archivos y devuelve sus entradas de archivo. */
    @FunctionalInterface
    public interface ChunkAnalyzer {
        /** Analiza el bloque; un bloque fallido puede devolver una lista vacia. */
        List<FileEntry> analyze(List<Path> chunk);
    }

    /** Constructor privado: la clase es un contenedor de utilidades. */
    private ChunkedModelRunner() {
    }

    /**
     * Ejecuta el analizador por bloques y fusiona los resultados.
     *
     * @param sources archivos ordenados
     * @param chunkSize tamano de bloque ({@code <= 0} deshabilita el particionado)
     * @param analyzer analizador de un bloque
     * @return entradas de archivo ordenadas y sin duplicados
     */
    public static List<FileEntry> run(List<Path> sources, int chunkSize, ChunkAnalyzer analyzer) {
        // 1) Sin particionado se delega directamente: menos copias y mismo resultado.
        if (chunkSize <= 0 || sources.size() <= chunkSize) {
            return analyzer.analyze(sources);
        }

        // 2) Fusion por ruta: un archivo pertenece a exactamente un bloque.
        Map<String, FileEntry> merged = new LinkedHashMap<>();
        for (int start = 0; start < sources.size(); start += chunkSize) {
            List<Path> chunk = sources.subList(start, Math.min(sources.size(), start + chunkSize));
            for (FileEntry entry : analyzer.analyze(chunk)) {
                merged.put(entry.path, entry);
            }
        }
        List<FileEntry> files = new ArrayList<>(merged.values());
        files.sort(Comparator.comparing(file -> file.path));
        return files;
    }
}
