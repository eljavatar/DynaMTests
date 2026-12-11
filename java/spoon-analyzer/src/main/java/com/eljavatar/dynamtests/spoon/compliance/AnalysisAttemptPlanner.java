package com.eljavatar.dynamtests.spoon.compliance;

import com.eljavatar.dynamtests.spoon.cli.CliOptions;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Construye la cascada de intentos de analisis.
 *
 * <p>Regla central: <b>subir el nivel de lenguaje nunca rompe sintaxis antigua</b>.
 * Un parser con {@code complianceLevel=21} acepta fuentes Java 7/8/11; el unico
 * fallo posible es "nivel demasiado bajo". Por eso la cascada solo avanza hacia
 * arriba y termina con un intento tolerante que descarta los archivos que Spoon
 * no puede parsear, preservando el resto del modelo.</p>
 */
public final class AnalysisAttemptPlanner {

    /**
     * Nivel maximo "preferido": Java 21 LTS.
     * Spoon 11.5.0 embebe JDT 3.46, que cubre Java 21 con seguridad; niveles
     * superiores (hasta 25) solo se intentan si el repositorio los declara.
     */
    public static final int PREFERRED_MAX = 21;

    /** Constructor privado: la clase es un contenedor de utilidades. */
    private AnalysisAttemptPlanner() {
    }

    /**
     * Planifica los intentos, sin duplicados y en orden determinista.
     *
     * @param decision nivel detectado o {@link ComplianceDecision#none(String)}
     * @param options opciones (para {@code --compliance-cascade})
     * @param charset charset resuelto por {@code EncodingPolicy}
     * @return intentos en el orden en que deben ejecutarse
     */
    public static List<AnalysisAttempt> plan(ComplianceDecision decision, CliOptions options, Charset charset) {
        List<Integer> ladder = new ArrayList<>();

        // 1) Primer intento: el nivel declarado por el repo (maxima fidelidad semantica).
        if (decision.hasLevel()) {
            ladder.add(decision.level());
        }

        // 2) Segundo intento: maximo preferido, solo si la cascada esta habilitada.
        if (options.complianceCascade()) {
            addIfAbsent(ladder, PREFERRED_MAX);
        }

        // 3) Sin ningun nivel (repos sin build file y cascada deshabilitada) se usa el preferido.
        if (ladder.isEmpty()) {
            ladder.add(PREFERRED_MAX);
        }

        List<AnalysisAttempt> attempts = new ArrayList<>();
        int index = 1;
        for (int level : ladder) {
            // 4) Intentos estrictos: cualquier violacion JLS aborta el intento y pasa al siguiente.
            attempts.add(new AnalysisAttempt(index++, level, false, charset, "strict:" + level));
        }

        if (options.complianceCascade()) {
            // 5) Intento tolerante final: se descartan los archivos invalidos y se conserva el resto.
            int tolerantLevel = Collections.max(ladder);
            attempts.add(new AnalysisAttempt(index, tolerantLevel, true, charset, "tolerant:" + tolerantLevel));
        }
        return List.copyOf(attempts);
    }

    /** Agrega un nivel solo si no estaba ya en la escalera. */
    private static void addIfAbsent(List<Integer> ladder, int level) {
        if (!ladder.contains(level)) {
            ladder.add(level);
        }
    }
}
