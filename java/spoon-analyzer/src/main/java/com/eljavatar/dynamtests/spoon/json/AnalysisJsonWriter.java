package com.eljavatar.dynamtests.spoon.json;

import com.eljavatar.dynamtests.spoon.AnalyzerException;
import com.eljavatar.dynamtests.spoon.cli.CliOptions;
import com.eljavatar.dynamtests.spoon.cli.ExitCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

/**
 * Escritura atomica del documento JSON.
 *
 * <p>Se escribe primero en un archivo temporal hermano y luego se mueve con
 * {@code ATOMIC_MOVE}. Si el JVM muere a mitad de la escritura, el cache del
 * wrapper Python no ve un JSON truncado: o esta el archivo anterior, o no hay
 * archivo, y en ambos casos el fallo se trata como cache miss.</p>
 */
public final class AnalysisJsonWriter {

    /** Opciones efectivas (para {@code --pretty}). */
    private final CliOptions options;

    /** Construye el writer. */
    public AnalysisJsonWriter(CliOptions options) {
        this.options = options;
    }

    /**
     * Serializa y publica el documento de forma atomica.
     *
     * @param document documento completo
     * @param output ruta final del JSON
     */
    public void write(Map<String, Object> document, Path output) {
        Path absolute = output.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        Path temporary = absolute.resolveSibling(absolute.getFileName() + ".tmp-" + ProcessHandle.current().pid());
        try {
            // 1) Se garantiza el directorio de salida antes de escribir el temporal.
            if (parent != null) {
                Files.createDirectories(parent);
            }
            // 2) Serializacion con orden de claves fijo (los mapas ya son LinkedHashMap).
            ObjectMapper mapper = new ObjectMapper();
            ObjectWriter writer = options.pretty() ? mapper.writerWithDefaultPrettyPrinter() : mapper.writer();
            writer.writeValue(temporary.toFile(), document);
            // 3) Publicacion atomica; si el sistema de archivos no la soporta, se degrada.
            try {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException ex) {
            // 4) Nunca se deja un temporal huerfano.
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // 5) Si el borrado falla, el error relevante sigue siendo el de escritura.
            }
            throw new AnalyzerException(ExitCodes.IO_ERROR, "cannot write analysis json: " + absolute, ex);
        }
    }
}
