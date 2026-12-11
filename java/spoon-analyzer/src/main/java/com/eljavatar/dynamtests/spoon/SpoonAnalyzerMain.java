package com.eljavatar.dynamtests.spoon;

import com.eljavatar.dynamtests.spoon.cli.CliOptions;
import com.eljavatar.dynamtests.spoon.cli.ExitCodes;
import com.eljavatar.dynamtests.spoon.collect.InheritanceIndexer;
import com.eljavatar.dynamtests.spoon.collect.SourceCache;
import com.eljavatar.dynamtests.spoon.collect.TypeCollector;
import com.eljavatar.dynamtests.spoon.compliance.AnalysisAttempt;
import com.eljavatar.dynamtests.spoon.compliance.AnalysisAttemptPlanner;
import com.eljavatar.dynamtests.spoon.compliance.ComplianceDecision;
import com.eljavatar.dynamtests.spoon.compliance.ComplianceLevelDetector;
import com.eljavatar.dynamtests.spoon.env.EncodingPolicy;
import com.eljavatar.dynamtests.spoon.env.JavaRuntimeCheck;
import com.eljavatar.dynamtests.spoon.json.AnalysisJsonWriter;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.FileEntry;
import com.eljavatar.dynamtests.spoon.model.ChunkedModelRunner;
import com.eljavatar.dynamtests.spoon.model.SpoonModelBuilder;
import com.eljavatar.dynamtests.spoon.report.AnalysisReport;
import com.eljavatar.dynamtests.spoon.scan.RepoScanner;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import spoon.reflect.CtModel;

/**
 * Punto de entrada del analizador auxiliar de Spoon.
 *
 * <p>Orquesta la secuencia completa: validar entorno, descubrir fuentes, decidir
 * el nivel de lenguaje, construir el modelo con cascada tolerante, indexar tipos,
 * herencia, firmas e invocaciones, y publicar el JSON de forma atomica.</p>
 *
 * <p>Todos los fallos se traducen a un codigo de salida estable; el wrapper
 * Python los convierte en un estado de {@code SpoonResult} y degrada a
 * tree-sitter sin abortar el minado.</p>
 */
public final class SpoonAnalyzerMain {

    /** Punto de entrada: traduce el codigo de retorno a codigo de proceso. */
    public static void main(String[] args) {
        System.exit(new SpoonAnalyzerMain().run(args));
    }

    /**
     * Ejecuta el analisis.
     *
     * @param args argumentos del proceso
     * @return codigo de salida segun {@link ExitCodes}
     */
    public int run(String[] args) {
        // 1) Parseo de opciones; un fallo de uso no debe producir stack trace.
        CliOptions options;
        try {
            options = CliOptions.parse(args);
        } catch (AnalyzerException ex) {
            return handleEarly(ex);
        }

        // 2) Politica de encoding (valida el charset solicitado).
        EncodingPolicy encodingPolicy;
        try {
            encodingPolicy = new EncodingPolicy(options.encoding());
        } catch (AnalyzerException ex) {
            return handleEarly(ex);
        }

        // 3) Acumulador de resultados: unico punto de escritura del documento.
        AnalysisReport report = new AnalysisReport(options, encodingPolicy);

        try {
            // 4) El runtime debe poder ejecutar Spoon 11.x (bytecode 17).
            JavaRuntimeCheck.requireMin(JavaRuntimeCheck.MIN_FEATURE);

            // 5) La raiz debe existir y ser un directorio.
            Path root = RepoScanner.requireProjectRoot(options.project());
            report.projectName(projectName(root));

            // 6) Descubrimiento de fuentes con include/exclude y limites.
            RepoScanner.ScanResult scanResult = new RepoScanner(options).scan(root);
            report.noteScan(scanResult);
            if (scanResult.files().isEmpty()) {
                System.err.println("[spoon-analyzer] no .java files found under " + root);
                return ExitCodes.NO_JAVA_FILES;
            }

            // 7) Nivel de lenguaje: deteccion + cascada.
            ComplianceDecision decision = ComplianceLevelDetector.detect(root, options);
            report.decision(decision);
            List<AnalysisAttempt> attempts = AnalysisAttemptPlanner.plan(decision, options, encodingPolicy.envCharset());
            report.plan(attempts);

            // 8) Cache de fuentes compartida por todos los bloques (evita releer archivos).
            SourceCache sources = new SourceCache(root, encodingPolicy);

            // 9) Analisis (posiblemente particionado) con degradacion por bloque.
            ChunkedModelRunner.ChunkAnalyzer analyzer =
                    chunk -> analyzeChunk(root, chunk, options, sources, report);
            List<FileEntry> files = ChunkedModelRunner.run(scanResult.files(), options.chunkSize(), analyzer);

            // 10) Si ningun archivo produjo tipos, el repositorio entero es inanalizable.
            boolean anyType = files.stream().anyMatch(file -> !file.types.isEmpty());
            if (!anyType) {
                System.err.println("[spoon-analyzer] no Spoon model could be built for " + root);
                return ExitCodes.MODEL_BUILD_FAILED;
            }

            // 11) Indices globales (herencia y subtipos) sobre el conjunto completo.
            Map<String, Object> index = InheritanceIndexer.link(files);

            // 12) Publicacion atomica del JSON.
            new AnalysisJsonWriter(options).write(report.document(files, index), options.output());
            return ExitCodes.OK;
        } catch (AnalyzerException ex) {
            // 13) Errores de negocio con codigo de salida explicito.
            return handleEarly(ex);
        } catch (Throwable throwable) {
            // 14) Cualquier fallo inesperado se reporta sin propagar el stack al wrapper.
            System.err.println("[spoon-analyzer] internal error: " + throwable);
            return ExitCodes.INTERNAL;
        }
    }

    /**
     * Analiza un bloque de archivos probando la cascada de intentos.
     *
     * @param root raiz del repositorio
     * @param chunk archivos del bloque
     * @param options opciones efectivas
     * @param sources cache de fuentes
     * @param report acumulador de resultados
     * @return entradas de archivo del bloque ({@code []} si todos los intentos fallan)
     */
    private List<FileEntry> analyzeChunk(Path root, List<Path> chunk, CliOptions options,
                                         SourceCache sources, AnalysisReport report) {
        SpoonModelBuilder builder = new SpoonModelBuilder(options);
        for (AnalysisAttempt attempt : report.plannedAttempts()) {
            // 1) Se intenta el siguiente nivel de la cascada.
            CtModel model = builder.tryBuild(root, chunk, attempt, report);
            if (model == null) {
                continue;
            }
            // 2) Se indexa el modelo con el mismo nivel de tolerancia del intento.
            TypeCollector collector = new TypeCollector(root, sources, report);
            List<FileEntry> entries = collector.collect(model, chunk, attempt.ignoreSyntaxErrors());
            int parsed = (int) entries.stream().filter(entry -> "OK".equals(entry.parseStatus)).count();
            // 3) El intento ganador queda registrado en environment.attempts[].
            report.recordSuccess(attempt, parsed, Math.max(0, entries.size() - parsed));
            return entries;
        }
        // 4) Todos los intentos fallaron para este bloque: el llamador decide si abortar.
        return List.of();
    }

    /** Nombre del directorio del proyecto (para el bloque {@code repo} del JSON). */
    private static String projectName(Path root) {
        Path fileName = root.getFileName();
        return fileName == null ? "repository" : fileName.toString();
    }

    /** Maneja un error temprano, incluido {@code --help} (codigo 0). */
    private static int handleEarly(AnalyzerException ex) {
        if (ex.exitCode() == ExitCodes.OK) {
            System.out.println(ex.getMessage());
            return ExitCodes.OK;
        }
        System.err.println("[spoon-analyzer] " + ex.getMessage());
        return ex.exitCode();
    }
}
