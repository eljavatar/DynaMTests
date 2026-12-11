package com.eljavatar.dynamtests.spoon.collect;

import com.eljavatar.dynamtests.spoon.AnalyzerException;
import com.eljavatar.dynamtests.spoon.env.EncodingPolicy;
import com.eljavatar.dynamtests.spoon.scan.RepoScanner;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Cache de texto fuente con indices de linea.
 *
 * <p>Spoon no conserva el texto original: solo posiciones. Para reproducir
 * {@code body}, {@code original_string} y los tipos tal como estan escritos se
 * necesita el archivo real. Se carga una sola vez por archivo (los repositorios
 * grandes repiten archivos entre tipos anidados) y se indexan los inicios de
 * linea para rebanar por linea/columna.</p>
 */
public final class SourceCache {

    /** Archivo fuente decodificado con sus inicios de linea. */
    public static final class SourceFile {

        /** Ruta relativa POSIX desde la raiz del repositorio. */
        private final String relativePath;
        /** Texto completo del archivo. */
        private final String text;
        /** Charset realmente usado al decodificar. */
        private final String encoding;
        /** Offset del primer caracter de cada linea (indice 0 = linea 1). */
        private final int[] lineStarts;

        /** Construye el archivo y calcula los inicios de linea. */
        private SourceFile(String relativePath, String text, String encoding) {
            this.relativePath = relativePath;
            this.text = text;
            this.encoding = encoding;
            // 1) Se registra el offset de cada linea para resolver (linea, columna) en O(1).
            List<Integer> starts = new ArrayList<>();
            starts.add(0);
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    starts.add(i + 1);
                }
            }
            this.lineStarts = new int[starts.size()];
            for (int i = 0; i < starts.size(); i++) {
                this.lineStarts[i] = starts.get(i);
            }
        }

        /** Ruta relativa POSIX del archivo. */
        public String relativePath() {
            return relativePath;
        }

        /** Texto completo del archivo. */
        public String text() {
            return text;
        }

        /** Charset usado para decodificar. */
        public String encoding() {
            return encoding;
        }

        /** Numero de lineas del archivo. */
        public int lineCount() {
            return lineStarts.length;
        }

        /** Convierte (linea, columna) 1-based a offset absoluto, con saturacion. */
        public int offset(int line, int column) {
            int safeLine = Math.max(1, Math.min(line, lineStarts.length));
            int lineStart = lineStarts[safeLine - 1];
            int lineEnd = safeLine < lineStarts.length ? lineStarts[safeLine] : text.length();
            int safeColumn = Math.max(1, column);
            return Math.min(lineStart + safeColumn - 1, lineEnd);
        }

        /** Rebanado por offsets absolutos, con saturacion al rango valido. */
        public String sliceOffsets(int startOffset, int endOffsetExclusive) {
            int start = Math.max(0, Math.min(startOffset, text.length()));
            int end = Math.max(start, Math.min(endOffsetExclusive, text.length()));
            return text.substring(start, end);
        }

        /**
         * Rebanado por lineas inclusivas (1-based), tal como se usa para cuerpos
         * y declaraciones completas. El resultado se recorta en los extremos.
         */
        public String sliceLines(int startLine, int endLine) {
            if (startLine < 1 || endLine < startLine) {
                return "";
            }
            int start = offset(startLine, 1);
            int end = endLine < lineStarts.length ? lineStarts[endLine] : text.length();
            return sliceOffsets(start, end).strip();
        }

        /**
         * Rebanado por (linea, columna) inclusivos en el extremo inicial.
         * El extremo final se toma como exclusivo para no arrastrar el caracter
         * siguiente cuando Spoon reporta la columna del ultimo caracter.
         */
        public String sliceColumns(int startLine, int startColumn, int endLine, int endColumn) {
            if (startLine < 1 || endLine < startLine) {
                return "";
            }
            int start = offset(startLine, Math.max(1, startColumn));
            int end = offset(endLine, Math.max(1, endColumn));
            return sliceOffsets(start, Math.max(start, end)).strip();
        }
    }

    /** Raiz del repositorio, usada para relativizar. */
    private final Path root;
    /** Politica de decoding con fallback. */
    private final EncodingPolicy encodingPolicy;
    /** Cache de archivos ya decodificados. */
    private final Map<String, SourceFile> cache = new HashMap<>();
    /** Archivos que fallaron al leerse (se recuerdan para no reintentar). */
    private final Map<String, Boolean> failures = new HashMap<>();

    /** Construye la cache para un repositorio. */
    public SourceCache(Path root, EncodingPolicy encodingPolicy) {
        this.root = root;
        this.encodingPolicy = encodingPolicy;
    }

    /** Sobrecarga que acepta el {@link java.io.File} que devuelve Spoon. */
    public String relative(java.io.File file) {
        return file == null ? null : relative(file.toPath());
    }

    /** Devuelve la ruta relativa POSIX de un archivo, o {@code null} si esta fuera de la raiz. */
    public String relative(Path file) {
        if (file == null) {
            return null;
        }
        try {
            Path normalized = file.toAbsolutePath().normalize();
            if (!normalized.startsWith(root)) {
                return null;
            }
            return RepoScanner.toPosix(root.relativize(normalized).toString());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** Sobrecarga que acepta el {@link java.io.File} que devuelve Spoon. */
    public SourceFile get(java.io.File file) {
        return file == null ? null : get(file.toPath());
    }

    /** Carga (o recupera de cache) un archivo; devuelve {@code null} si no se puede leer. */
    public SourceFile get(Path file) {
        String relative = relative(file);
        if (relative == null) {
            return null;
        }
        if (cache.containsKey(relative)) {
            return cache.get(relative);
        }
        if (failures.containsKey(relative)) {
            return null;
        }
        try {
            // 2) La lectura aplica el fallback UTF-8 -> ISO-8859-1 definido por EncodingPolicy.
            EncodingPolicy.DecodedText decoded = encodingPolicy.read(file);
            SourceFile sourceFile = new SourceFile(relative, decoded.text(), decoded.encoding());
            cache.put(relative, sourceFile);
            return sourceFile;
        } catch (AnalyzerException ex) {
            failures.put(relative, Boolean.TRUE);
            return null;
        }
    }

    /** Carga un archivo a partir de su ruta relativa POSIX. */
    public SourceFile getByRelative(String relativePath) {
        if (relativePath == null || relativePath.isEmpty()) {
            return null;
        }
        return get(root.resolve(relativePath));
    }

    /** SHA-1 hexadecimal de un texto (para verificar el rebanado desde Python). */
    public static String sha1Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            // SHA-1 es obligatorio en toda JVM: si falta, el problema es del entorno.
            return "unavailable";
        }
    }
}
