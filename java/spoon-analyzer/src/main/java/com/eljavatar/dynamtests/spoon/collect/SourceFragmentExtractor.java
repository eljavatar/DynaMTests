package com.eljavatar.dynamtests.spoon.collect;

import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.MethodEntry;
import spoon.reflect.cu.SourcePosition;
import spoon.reflect.declaration.CtType;

/**
 * Rebanado de fragmentos textuales desde el fuente original.
 *
 * <p>Spoon no expone el texto de un nodo, solo su posicion. El consumidor Python
 * necesita {@code body}, {@code original_string} y la cabecera de declaracion
 * para no perder paridad con {@code ClassParser}. Este extractor resuelve esas
 * tres cosas y deja un SHA-1 del cuerpo para que Python pueda verificar su
 * propio rebanado.</p>
 */
public final class SourceFragmentExtractor {

    /** Longitud maxima que se examina buscando la llave de apertura del tipo. */
    private static final int MAX_HEADER_SCAN = 8000;

    /** Constructor privado: la clase es un contenedor de utilidades. */
    private SourceFragmentExtractor() {
    }

    /**
     * Localiza el rango del cuerpo/declaracion de un metodo y calcula su hash.
     *
     * @param method destino mutable
     * @param position posicion del ejecutable en Spoon
     * @param sourceFile archivo fuente
     */
    public static void attachBody(MethodEntry method, SourcePosition position, SourceCache.SourceFile sourceFile) {
        // 1) Sin posicion valida no hay texto: se deja constancia con body_present=false.
        if (sourceFile == null || position == null || !position.isValidPosition()) {
            method.bodyPresent = false;
            return;
        }
        int startLine = position.getLine();
        int endLine = position.getEndLine();
        // 2) Se guardan las lineas para que Python pueda rebanar si lo necesita.
        method.bodyStartLine = startLine;
        method.bodyEndLine = endLine;
        // 3) El texto cubre la declaracion completa (firma + cuerpo), igual que match_from_span.
        String slice = sourceFile.sliceLines(startLine, endLine);
        method.bodyPresent = !slice.isEmpty();
        method.bodySha1 = slice.isEmpty() ? null : SourceCache.sha1Hex(slice);
    }

    /**
     * Reconstruye la cabecera de declaracion de un tipo desde el fuente.
     *
     * <p>Se toma el texto desde la primera linea de la declaracion hasta la llave
     * de apertura del cuerpo, ignorando llaves dentro de comentarios, cadenas y
     * literales de caracter. El resultado se normaliza a una sola linea para que
     * el adaptador pueda compararlo con {@code class_signature}.</p>
     *
     * @param type tipo de Spoon
     * @param sourceFile archivo fuente
     * @return cabecera normalizada, o {@code ""} si no se pudo reconstruir
     */
    public static String typeHeader(CtType<?> type, SourceCache.SourceFile sourceFile) {
        if (sourceFile == null) {
            return "";
        }
        SourcePosition position = type.getPosition();
        if (position == null || !position.isValidPosition()) {
            return "";
        }
        String text = sourceFile.text();
        int start = sourceFile.offset(position.getLine(), 1);
        int limit = Math.min(text.length(), start + MAX_HEADER_SCAN);

        // 1) Maquina de estados minima para no confundir una llave dentro de un
        //    comentario o de una cadena con la llave de apertura del tipo.
        boolean inLineComment = false;
        boolean inBlockComment = false;
        boolean inString = false;
        boolean inChar = false;
        boolean escaped = false;
        for (int i = start; i < limit; i++) {
            char current = text.charAt(i);
            if (inLineComment) {
                if (current == '\n') {
                    inLineComment = false;
                }
                continue;
            }
            if (inBlockComment) {
                if (current == '*' && i + 1 < limit && text.charAt(i + 1) == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (inString || inChar) {
                if (escaped) {
                    escaped = false;
                } else if (current == '\\') {
                    escaped = true;
                } else if (inString && current == '"') {
                    inString = false;
                } else if (inChar && current == '\'') {
                    inChar = false;
                }
                continue;
            }
            if (current == '/' && i + 1 < limit && text.charAt(i + 1) == '/') {
                inLineComment = true;
                i++;
                continue;
            }
            if (current == '/' && i + 1 < limit && text.charAt(i + 1) == '*') {
                inBlockComment = true;
                i++;
                continue;
            }
            if (current == '"') {
                inString = true;
                continue;
            }
            if (current == '\'') {
                inChar = true;
                continue;
            }
            if (current == '{') {
                // 2) Primera llave estructural: ahi termina la cabecera.
                return normalizeHeader(text.substring(start, i));
            }
        }
        // 3) Sin llave (por ejemplo un archivo truncado): se devuelve la primera linea.
        return normalizeHeader(sourceFile.sliceLines(position.getLine(), position.getLine()));
    }

    /** Normaliza la cabecera a una sola linea con espacios colapsados. */
    private static String normalizeHeader(String raw) {
        return raw.replaceAll("\\s+", " ").trim();
    }
}
