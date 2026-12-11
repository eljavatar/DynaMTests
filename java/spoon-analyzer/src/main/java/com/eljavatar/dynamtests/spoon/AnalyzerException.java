package com.eljavatar.dynamtests.spoon;

/**
 * Excepcion de negocio del analizador.
 *
 * <p>Cada instancia transporta el codigo de salida del proceso para que
 * {@code SpoonAnalyzerMain} no tenga que decidirlo en varios sitios. El wrapper
 * Python traduce ese codigo a un estado de {@code SpoonResult}.</p>
 */
public class AnalyzerException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** Codigo de salida del proceso asociado a esta condicion. */
    private final int exitCode;

    /** Construye la excepcion con codigo, mensaje y sin causa. */
    public AnalyzerException(int exitCode, String message) {
        super(message);
        this.exitCode = exitCode;
    }

    /** Construye la excepcion con codigo, mensaje y causa encadenada. */
    public AnalyzerException(int exitCode, String message, Throwable cause) {
        super(message, cause);
        this.exitCode = exitCode;
    }

    /** Devuelve el codigo de salida del proceso que corresponde a esta condicion. */
    public int exitCode() {
        return exitCode;
    }
}
