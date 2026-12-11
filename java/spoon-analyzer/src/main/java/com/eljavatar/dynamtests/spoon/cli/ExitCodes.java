package com.eljavatar.dynamtests.spoon.cli;

/**
 * Codigos de salida del analizador.
 *
 * <p>Es un contrato publico con {@code spoon_analyzer.py}: el wrapper los mapea
 * a la taxonomia {@code ok | usage | error | ...} y decide si degrada a
 * tree-sitter. Cambiar un valor aqui es un cambio de contrato.</p>
 */
public final class ExitCodes {

    /** Modelo construido, posiblemente parcial (archivos descartados en el intento tolerante). */
    public static final int OK = 0;

    /** Argumentos invalidos o incompletos. */
    public static final int USAGE = 2;

    /** El JDK que ejecuta el JAR es menor de 17. */
    public static final int JDK_TOO_OLD = 3;

    /** {@code --project} no existe o no es un directorio. */
    public static final int BAD_PROJECT = 4;

    /** El repositorio no contiene archivos {@code .java} analizables. */
    public static final int NO_JAVA_FILES = 5;

    /** Todos los intentos de construccion del modelo fallaron. */
    public static final int MODEL_BUILD_FAILED = 6;

    /** Error de entrada/salida al escribir el JSON de salida. */
    public static final int IO_ERROR = 7;

    /** Fallo interno inesperado. */
    public static final int INTERNAL = 8;

    /** Constructor privado: la clase es solo un contenedor de constantes. */
    private ExitCodes() {
    }
}
