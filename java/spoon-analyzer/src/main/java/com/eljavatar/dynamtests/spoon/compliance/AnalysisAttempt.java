package com.eljavatar.dynamtests.spoon.compliance;

import java.nio.charset.Charset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Un intento concreto de construccion del modelo.
 *
 * @param index ordinal 1..n del intento dentro de la cascada
 * @param complianceLevel nivel de lenguaje solicitado a Spoon
 * @param ignoreSyntaxErrors si Spoon debe descartar archivos invalidos en lugar de fallar
 * @param charset charset con el que Spoon lee las fuentes
 * @param label etiqueta legible ({@code strict:8}, {@code tolerant:21})
 */
public record AnalysisAttempt(int index, int complianceLevel, boolean ignoreSyntaxErrors,
                              Charset charset, String label) {

    /** Representacion del intento para el bloque {@code environment.attempts[]} del JSON. */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("index", index);
        map.put("label", label);
        map.put("compliance_level", complianceLevel);
        map.put("ignore_syntax_errors", ignoreSyntaxErrors);
        map.put("encoding", charset.name());
        return map;
    }
}
