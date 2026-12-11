package com.eljavatar.dynamtests.spoon.env;

import com.eljavatar.dynamtests.spoon.AnalyzerException;
import com.eljavatar.dynamtests.spoon.cli.ExitCodes;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Politica de lectura de fuentes y de encoding del analizador.
 *
 * <p>Spoon necesita un unico charset para parsear; los repositorios historicos
 * mezclan UTF-8 con ISO-8859-1. Esta clase resuelve el charset de Spoon y, para
 * el rebanado textual (cuerpos y firmas), aplica un fallback por archivo para no
 * corromper el texto que se propaga al corpus.</p>
 */
public final class EncodingPolicy {

    /** Texto decodificado junto con el charset realmente usado. */
    public record DecodedText(String text, String encoding) {
    }

    /** Charset que se pasa a {@code Environment#setEncoding}. */
    private final Charset envCharset;
    /** Indica si el modo es {@code auto} (UTF-8 con fallback por archivo). */
    private final boolean auto;

    /**
     * Construye la politica a partir del valor de {@code --encoding}.
     *
     * @param setting {@code auto} o el nombre de un charset
     */
    public EncodingPolicy(String setting) {
        // 1) Se normaliza el valor para aceptar mayusculas y espacios accidentales.
        String normalized = setting == null ? "auto" : setting.trim();
        // 2) "auto" significa: Spoon parsea como UTF-8 y la lectura textual hace fallback.
        this.auto = normalized.isEmpty() || normalized.equalsIgnoreCase("auto");
        if (this.auto) {
            this.envCharset = StandardCharsets.UTF_8;
        } else {
            try {
                this.envCharset = Charset.forName(normalized.toLowerCase(Locale.ROOT));
            } catch (RuntimeException ex) {
                throw new AnalyzerException(ExitCodes.USAGE, "unsupported encoding: " + setting, ex);
            }
        }
    }

    /** Charset que se entrega a Spoon. */
    public Charset envCharset() {
        return envCharset;
    }

    /** Etiqueta del charset de Spoon, para el JSON de salida. */
    public String envCharsetName() {
        return envCharset.name();
    }

    /**
     * Lee un archivo aplicando fallback UTF-8 -> ISO-8859-1 en modo auto.
     *
     * @param file archivo Java a leer
     * @return texto decodificado y charset usado
     */
    public DecodedText read(Path file) {
        byte[] bytes;
        try {
            // 3) Se leen los bytes completos: el rebanado posterior necesita offsets exactos.
            bytes = Files.readAllBytes(file);
        } catch (IOException ex) {
            throw new AnalyzerException(ExitCodes.IO_ERROR, "cannot read source file: " + file, ex);
        }

        // 4) Se elimina el BOM UTF-8 si esta presente para no desplazar las columnas.
        int offset = 0;
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            offset = 3;
        }

        if (!auto) {
            // 5) Charset explicito: se decodifica sin fallback, respetando la eleccion del usuario.
            return new DecodedText(new String(bytes, offset, bytes.length - offset, envCharset), envCharset.name());
        }

        // 6) Modo auto: primero UTF-8 estricto; si falla, ISO-8859-1 nunca falla.
        try {
            var decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            String text = decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
            return new DecodedText(text, "UTF-8");
        } catch (CharacterCodingException ex) {
            return new DecodedText(new String(bytes, offset, bytes.length - offset, StandardCharsets.ISO_8859_1),
                    "ISO-8859-1");
        }
    }
}
