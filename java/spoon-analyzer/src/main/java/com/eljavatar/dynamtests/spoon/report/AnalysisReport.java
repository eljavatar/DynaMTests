package com.eljavatar.dynamtests.spoon.report;

import com.eljavatar.dynamtests.spoon.cli.CliOptions;
import com.eljavatar.dynamtests.spoon.compliance.AnalysisAttempt;
import com.eljavatar.dynamtests.spoon.compliance.ComplianceDecision;
import com.eljavatar.dynamtests.spoon.env.EncodingPolicy;
import com.eljavatar.dynamtests.spoon.env.JavaRuntimeCheck;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument;
import com.eljavatar.dynamtests.spoon.scan.RepoScanner;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Acumulador de resultados del analisis.
 *
 * <p>Centraliza todo lo que el JSON necesita del entorno: intentos y su
 * resultado, contadores, diagnosticos y la decision de compliance. Al ser el
 * unico punto de escritura, el documento final no depende del orden en que los
 * collectors terminen.</p>
 */
public final class AnalysisReport {

    /** Fallback de version cuando el MANIFEST sombreado no expone la implementacion. */
    private static final String SPOON_VERSION_FALLBACK = "11.5.0";

    /** Opciones efectivas de la ejecucion. */
    private final CliOptions options;
    /** Politica de encoding resuelta. */
    private final EncodingPolicy encodingPolicy;
    /** Decision de compliance (se fija antes de planificar intentos). */
    private ComplianceDecision decision = ComplianceDecision.none("not detected");
    /** Intentos planificados. */
    private final List<AnalysisAttempt> plannedAttempts = new ArrayList<>();
    /** Resultado de cada intento, en el orden de ejecucion. */
    private final List<Map<String, Object>> attemptResults = new ArrayList<>();
    /** Contadores globales. */
    private final AnalysisDocument.Stats stats = new AnalysisDocument.Stats();
    /** Diagnosticos acumulados. */
    private final List<AnalysisDocument.DiagnosticEntry> diagnostics = new ArrayList<>();
    /** Archivos omitidos por tamano. */
    private final List<String> skippedTooLarge = new ArrayList<>();
    /** Nombre del directorio del proyecto. */
    private String projectName = "";
    /** Nombre legible del archivo temporal de escritura. */
    private String temporaryOutput = "";

    /** Construye el reporte con las opciones y la politica de encoding. */
    public AnalysisReport(CliOptions options, EncodingPolicy encodingPolicy) {
        this.options = options;
        this.encodingPolicy = encodingPolicy;
    }

    /** Fija la decision de compliance. */
    public void decision(ComplianceDecision decision) {
        this.decision = decision;
    }

    /** Fija el nombre del proyecto analizado. */
    public void projectName(String projectName) {
        this.projectName = projectName;
    }

    /** Registra el nombre del archivo temporal de salida. */
    public void temporaryOutput(String temporaryOutput) {
        this.temporaryOutput = temporaryOutput;
    }

    /** Nombre del archivo temporal de salida. */
    public String temporaryOutput() {
        return temporaryOutput;
    }

    /** Registra el resultado del recorrido del repositorio. */
    public void noteScan(RepoScanner.ScanResult scanResult) {
        // 1) Se fijan los conteos de descubrimiento y los descartes previos al parseo.
        stats.filesScanned = scanResult.files().size();
        stats.filesSkippedTooLarge = scanResult.skippedTooLarge().size();
        stats.filesTruncatedByLimit = scanResult.truncatedByLimit();
        skippedTooLarge.addAll(scanResult.skippedTooLarge());
        for (String skipped : scanResult.skippedTooLarge()) {
            diagnostics.add(new AnalysisDocument.DiagnosticEntry("WARNING", "FILE_TOO_LARGE", skipped, -1, -1,
                    "file skipped: larger than --max-file-size-mb"));
        }
        if (scanResult.truncatedByLimit() > 0) {
            diagnostics.add(new AnalysisDocument.DiagnosticEntry("WARNING", "FILES_TRUNCATED", "", -1, -1,
                    scanResult.truncatedByLimit() + " files skipped by --max-files"));
        }
    }

    /** Registra el plan de intentos que se va a ejecutar. */
    public void plan(List<AnalysisAttempt> attempts) {
        plannedAttempts.clear();
        plannedAttempts.addAll(attempts);
    }

    /** Registra un intento fallido con su causa. */
    public void recordFailure(AnalysisAttempt attempt, Throwable cause) {
        // 2) Se guarda el intento con su desenlace para que el JSON documente la cascada.
        Map<String, Object> result = attempt.toMap();
        result.put("outcome", "FAILED");
        result.put("error", cause == null ? "" : abbreviate(cause.toString()));
        attemptResults.add(result);
        diagnostics.add(new AnalysisDocument.DiagnosticEntry("WARNING", "ATTEMPT_FAILED", "", -1, -1,
                "attempt " + attempt.label() + " failed: " + (cause == null ? "unknown" : abbreviate(cause.toString()))));
    }

    /** Registra el intento ganador y sus conteos. */
    public void recordSuccess(AnalysisAttempt attempt, int filesInModel, int filesDropped) {
        // 3) En modo particionado el mismo intento gana varias veces: se registra una sola.
        for (Map<String, Object> existing : attemptResults) {
            if ("MODEL_BUILT".equals(existing.get("outcome"))
                    && String.valueOf(existing.get("label")).equals(attempt.label())) {
                stats.filesParsed += filesInModel;
                stats.filesDropped += filesDropped;
                return;
            }
        }
        Map<String, Object> result = attempt.toMap();
        result.put("outcome", "MODEL_BUILT");
        result.put("files_in_model", filesInModel);
        result.put("files_dropped", filesDropped);
        attemptResults.add(result);
        stats.filesParsed += filesInModel;
        stats.filesDropped += filesDropped;
    }

    /** Agrega un diagnostico arbitrario (sintaxis, tipos no resueltos, ...). */
    public void addDiagnostic(String severity, String kind, String file, int line, int column, String message) {
        diagnostics.add(new AnalysisDocument.DiagnosticEntry(severity, kind, file, line, column, abbreviate(message)));
    }

    /** Contadores globales mutables. */
    public AnalysisDocument.Stats stats() {
        return stats;
    }

    /** Diagnosticos acumulados. */
    public List<AnalysisDocument.DiagnosticEntry> diagnostics() {
        return diagnostics;
    }

    /** Intentos planificados. */
    public List<AnalysisAttempt> plannedAttempts() {
        return List.copyOf(plannedAttempts);
    }

    /** Entorno resuelto para el documento JSON. */
    public AnalysisDocument.EnvironmentInfo environment() {
        // 4) El nivel efectivo es el del intento ganador; si ninguno gano, el primero planificado.
        int effective = plannedAttempts.isEmpty() ? -1 : plannedAttempts.get(plannedAttempts.size() - 1).complianceLevel();
        boolean ignoreSyntaxErrors = plannedAttempts.isEmpty()
                ? false
                : plannedAttempts.get(plannedAttempts.size() - 1).ignoreSyntaxErrors();
        for (int index = attemptResults.size() - 1; index >= 0; index--) {
            if ("MODEL_BUILT".equals(attemptResults.get(index).get("outcome"))) {
                Object level = attemptResults.get(index).get("compliance_level");
                Object ignore = attemptResults.get(index).get("ignore_syntax_errors");
                effective = level instanceof Integer ? (Integer) level : effective;
                ignoreSyntaxErrors = Boolean.TRUE.equals(ignore);
                break;
            }
        }

        List<Integer> candidates = new ArrayList<>();
        for (AnalysisAttempt attempt : plannedAttempts) {
            if (!candidates.contains(attempt.complianceLevel())) {
                candidates.add(attempt.complianceLevel());
            }
        }

        return new AnalysisDocument.EnvironmentInfo(
                JavaRuntimeCheck.feature(),
                JavaRuntimeCheck.version(),
                JavaRuntimeCheck.vendor(),
                options.compliance(),
                effective,
                decision.source(),
                decision.evidence(),
                List.copyOf(candidates),
                true,
                ignoreSyntaxErrors,
                encodingPolicy.envCharsetName(),
                spoonVersion(),
                List.copyOf(attemptResults)
        );
    }

    /** Version de Spoon embebida en el JAR. */
    public String spoonVersion() {
        try {
            Package spoonPackage = spoon.Launcher.class.getPackage();
            String version = spoonPackage == null ? null : spoonPackage.getImplementationVersion();
            return version == null || version.isBlank() ? SPOON_VERSION_FALLBACK : version;
        } catch (RuntimeException ex) {
            return SPOON_VERSION_FALLBACK;
        }
    }

    /** Documento completo listo para serializar. */
    public Map<String, Object> document(List<AnalysisDocument.FileEntry> files, Map<String, Object> index) {
        // 5) Se recalcula el resumen de tipos a partir de los archivos, para que no haya deriva.
        int types = 0;
        int methods = 0;
        int constructors = 0;
        int parsedFiles = 0;
        for (AnalysisDocument.FileEntry file : files) {
            if ("OK".equals(file.parseStatus)) {
                parsedFiles++;
            }
            types += file.types.size();
            for (AnalysisDocument.TypeEntry type : file.types) {
                methods += type.methods.size();
                constructors += type.constructors.size();
            }
        }
        stats.types = types;
        stats.methods = methods;
        stats.constructors = constructors;
        // 6) Los conteos de archivos se derivan del resultado final, no de cada bloque.
        stats.filesParsed = parsedFiles;
        stats.filesDropped = Math.max(0, files.size() - parsedFiles);

        Map<String, Object> document = AnalysisDocument.build(environment(), projectName, options.project(),
                stats, diagnostics, files, index);
        // 6) Se anexa el detalle de descartes por tamano (auditoria del minado).
        Map<String, Object> repo = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, Object> existingRepo = (Map<String, Object>) document.get("repo");
        repo.putAll(existingRepo);
        repo.put("skipped_too_large", List.copyOf(skippedTooLarge));
        document.put("repo", repo);
        return document;
    }

    /** Abrevia mensajes largos para no inundar el JSON con stack traces. */
    private static String abbreviate(String message) {
        String singleLine = message.replace('\n', ' ').replace('\r', ' ').trim();
        return singleLine.length() <= 500 ? singleLine : singleLine.substring(0, 500) + "...";
    }
}
