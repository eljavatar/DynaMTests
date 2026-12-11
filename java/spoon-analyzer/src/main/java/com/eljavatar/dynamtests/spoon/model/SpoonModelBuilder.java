package com.eljavatar.dynamtests.spoon.model;

import com.eljavatar.dynamtests.spoon.cli.CliOptions;
import com.eljavatar.dynamtests.spoon.compliance.AnalysisAttempt;
import com.eljavatar.dynamtests.spoon.report.AnalysisReport;
import java.nio.file.Path;
import java.util.List;
import spoon.Launcher;
import spoon.compiler.Environment;
import spoon.reflect.CtModel;

/**
 * Construccion del modelo de Spoon en modo tolerante.
 *
 * <p>Todas las banderas que hacen posible analizar repositorios sin classpath ni
 * build funcional viven aqui y en ningun otro sitio: {@code noClasspath},
 * {@code complianceLevel}, {@code ignoreSyntaxErrors} y {@code encoding}.</p>
 */
public final class SpoonModelBuilder {

    /** Opciones efectivas de la ejecucion. */
    private final CliOptions options;

    /** Construye el builder con las opciones de la ejecucion. */
    public SpoonModelBuilder(CliOptions options) {
        this.options = options;
    }

    /**
     * Intenta construir el modelo para un intento de la cascada.
     *
     * @param root raiz del repositorio
     * @param sources archivos seleccionados por {@code RepoScanner}
     * @param attempt nivel de compliance, tolerancia y charset
     * @param report acumulador donde se registran fallos y diagnosticos
     * @return el modelo, o {@code null} si el intento fallo
     */
    public CtModel tryBuild(Path root, List<Path> sources, AnalysisAttempt attempt, AnalysisReport report) {
        // 1) Launcher es la fachada publica; no usa Maven ni resuelve dependencias externas.
        Launcher launcher = new Launcher();
        Environment environment = launcher.getEnvironment();

        // 2) Modo no-classpath: las referencias ausentes quedan sin ligar en lugar de abortar.
        environment.setNoClasspath(true);
        // 3) Nivel de lenguaje del codigo analizado (independiente del JDK que ejecuta el JAR).
        environment.setComplianceLevel(attempt.complianceLevel());
        // 4) En el intento tolerante Spoon elimina los archivos con violaciones JLS
        //    en vez de fallar el batch completo.
        environment.setIgnoreSyntaxErrors(attempt.ignoreSyntaxErrors());
        // 5) Charset explicito: evita depender del default de la plataforma.
        environment.setEncoding(attempt.charset());
        // 6) No se necesitan comentarios ni reimpresion: menos memoria y salida determinista.
        environment.setCommentEnabled(false);
        environment.setAutoImports(false);
        // 7) Se silencia el logger de Spoon; los diagnosticos se recogen por nuestra cuenta.
        environment.setLevel("OFF");
        // 8) Sin features preview: mismo input produce el mismo modelo.
        environment.setPreviewFeaturesEnabled(false);

        // 9) Classpath opcional (vacio en la Tarea 1: no-classpath puro).
        if (!options.sourceClasspath().isEmpty()) {
            try {
                environment.setSourceClasspath(options.sourceClasspath().toArray(new String[0]));
            } catch (RuntimeException ex) {
                // 10) Un classpath invalido no invalida el analisis: se ignora y se reporta.
                report.addDiagnostic("WARNING", "CLASSPATH_IGNORED", "", -1, -1, ex.toString());
            }
        }

        // 11) Se agregan los archivos uno a uno para controlar exactamente que entra al modelo.
        for (Path source : sources) {
            launcher.addInputResource(source.toString());
        }

        try {
            // 12) Construccion del AST completo en memoria.
            launcher.buildModel();
            return launcher.getModel();
        } catch (Exception ex) {
            // 13) El fallo se registra y el planner pasa al siguiente nivel de la cascada.
            report.recordFailure(attempt, ex);
            return null;
        }
    }
}
