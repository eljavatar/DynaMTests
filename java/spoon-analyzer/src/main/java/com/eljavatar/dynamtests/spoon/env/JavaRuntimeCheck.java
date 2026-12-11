package com.eljavatar.dynamtests.spoon.env;

import com.eljavatar.dynamtests.spoon.AnalyzerException;
import com.eljavatar.dynamtests.spoon.cli.ExitCodes;

/**
 * Verificacion del JDK que ejecuta el analizador.
 *
 * <p>Spoon 11.x esta compilado a bytecode 17, por lo que un JDK 11 produce
 * {@code UnsupportedClassVersionError}. Esta clase convierte ese fallo opaco en
 * un codigo de salida accionable ({@link ExitCodes#JDK_TOO_OLD}).</p>
 */
public final class JavaRuntimeCheck {

    /** Version minima del runtime. */
    public static final int MIN_FEATURE = 17;

    /** Constructor privado: la clase es un contenedor de utilidades. */
    private JavaRuntimeCheck() {
    }

    /**
     * Lanza {@link AnalyzerException} si el runtime es menor que {@code min}.
     *
     * @param min version minima requerida (17)
     */
    public static void requireMin(int min) {
        int feature = feature();
        if (feature < min) {
            throw new AnalyzerException(ExitCodes.JDK_TOO_OLD,
                    "spoon-analyzer requires JDK >= " + min + " to run, found JDK " + feature
                            + ". Point --spoon_java (Python) to a JDK 17+ installation.");
        }
    }

    /** Version mayor del runtime, por ejemplo {@code 17}. */
    public static int feature() {
        return Runtime.version().feature();
    }

    /** Version completa del runtime, por ejemplo {@code 17.0.9}. */
    public static String version() {
        return System.getProperty("java.version", "unknown");
    }

    /** Vendedor del runtime, por ejemplo {@code Eclipse Adoptium}. */
    public static String vendor() {
        return System.getProperty("java.vendor", "unknown");
    }
}
