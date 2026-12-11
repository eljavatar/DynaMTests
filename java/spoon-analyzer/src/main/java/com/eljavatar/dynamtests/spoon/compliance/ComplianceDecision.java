package com.eljavatar.dynamtests.spoon.compliance;

/**
 * Decision sobre el nivel de lenguaje a usar para un repositorio.
 *
 * @param level nivel detectado ({@code -1} cuando no hay evidencia y se usara el maximo)
 * @param source origen de la decision ({@code cli}, {@code cli:max}, {@code pom.xml:...},
 *               {@code fallback:max}, ...)
 * @param evidence texto exacto que la sustenta (clave=valor y archivo), para auditoria
 */
public record ComplianceDecision(int level, String source, String evidence) {

    /** Decision sin evidencia: el planner usara el maximo soportado. */
    public static ComplianceDecision none(String evidence) {
        return new ComplianceDecision(-1, "fallback:max", evidence);
    }

    /** Decision fijada explcitamente por linea de comandos. */
    public static ComplianceDecision fromCli(int level) {
        return new ComplianceDecision(level, "cli", "--compliance=" + level);
    }

    /** Decision fijada por {@code --compliance max}. */
    public static ComplianceDecision max() {
        return new ComplianceDecision(-1, "cli:max", "--compliance=max");
    }

    /** Indica si existe un nivel concreto que intentar primero. */
    public boolean hasLevel() {
        return level > 0;
    }
}
