package com.eljavatar.dynamtests.spoon.collect;

import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.MethodEntry;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.ParamEntry;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.TypeRef;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import spoon.reflect.code.CtBlock;
import spoon.reflect.cu.SourcePosition;
import spoon.reflect.declaration.CtAnnotation;
import spoon.reflect.declaration.CtConstructor;
import spoon.reflect.declaration.CtExecutable;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.declaration.CtParameter;
import spoon.reflect.declaration.ModifierKind;
import spoon.reflect.reference.CtTypeReference;

/**
 * Construccion de firmas de metodos y constructores.
 *
 * <p>Las firmas se derivan del modelo de Spoon, pero el <b>texto</b> de cada tipo
 * se toma del fuente cuando la posicion es valida. Es la unica forma de que
 * {@code Map.Entry<String,@NullableString>} sobreviva sin que Spoon lo reimprima
 * como {@code java.util.Map.Entry<...>}.</p>
 */
public final class SignatureBuilder {

    /** Constructor privado: la clase es un contenedor de utilidades. */
    private SignatureBuilder() {
    }

    /**
     * Completa un {@link MethodEntry} a partir del ejecutable de Spoon.
     *
     * @param executable metodo o constructor de Spoon
     * @param method destino mutable
     * @param sourceFile archivo fuente del ejecutable (para el texto de los tipos)
     */
    public static void fill(CtExecutable<?> executable, MethodEntry method, SourceCache.SourceFile sourceFile) {
        // 1) Identidad: nombre y naturaleza del ejecutable.
        method.name = executable.getSimpleName();
        method.isConstructor = executable instanceof CtConstructor;
        method.kind = method.isConstructor ? "CONSTRUCTOR" : "METHOD";

        // 2) Modificadores: CtExecutable no expone getModifiers(); se consulta en la
        //    implementacion concreta (metodo o constructor).
        Set<ModifierKind> modifiers = modifiersOf(executable);
        for (ModifierKind modifier : modifiers) {
            method.modifiers.add(modifier.name().toLowerCase(Locale.ROOT));
            if (modifier == ModifierKind.STATIC) {
                method.isStatic = true;
            }
            if (modifier == ModifierKind.ABSTRACT) {
                method.isAbstract = true;
            }
        }

        // 2b) Anotaciones: permiten reconocer @Test sin heuristica sobre el texto.
        try {
            for (CtAnnotation<?> annotation : executable.getAnnotations()) {
                method.annotations.add(annotation.getAnnotationType().getSimpleName());
            }
        } catch (RuntimeException ex) {
            // 1) Una anotacion no resoluble no debe invalidar la firma del metodo.
        }

        // 3) Un ejecutable sin cuerpo tambien es abstracto a efectos del consumidor
        //    (metodos de interfaz y declaraciones nativas).
        if (!method.isAbstract && body(executable) == null && !method.isConstructor) {
            method.isAbstract = true;
        }

        // 4) Parametros: texto del tipo, nombre y varargs.
        List<CtParameter<?>> parameters = executable.getParameters();
        for (CtParameter<?> parameter : parameters) {
            String typeText = typeText(parameter.getType(), sourceFile);
            method.parameters.add(new ParamEntry(parameter.getSimpleName(), typeText, "REFERENCE",
                    isResolved(parameter.getType()), parameter.isVarArgs()));
            method.parameterTypes.add(typeText);
            if (parameter.isVarArgs()) {
                method.isVarargs = true;
            }
        }

        // 5) Tipo de retorno: los constructores no tienen.
        if (executable instanceof CtMethod<?> ctMethod) {
            method.returnType = toTypeRef(ctMethod.getType());
        }

        // 6) Firmas: la corta con tipos y dos variantes completas, siguiendo el
        //    formato que consume dependency_parser_utils (modificadores + retorno +
        //    nombre + parentesis) para que el adaptador pueda compararlas.
        String modifiersText = String.join(" ", method.modifiers);
        String returnText = method.returnType == null ? "" : method.returnType.qualifiedName();
        String typesOnly = String.join(", ", method.parameterTypes);
        List<String> withNames = new ArrayList<>();
        for (ParamEntry parameter : method.parameters) {
            withNames.add(parameter.type() + " " + parameter.name());
        }
        String prefix = (modifiersText.isEmpty() ? "" : modifiersText + " ")
                + (method.isConstructor ? "" : returnText + " ");
        method.signature = method.name + "(" + typesOnly + ")";
        method.fullSignature = (prefix + method.name + "(" + String.join(", ", withNames) + ")").trim();
        method.fullSignatureParameters = (prefix + method.name + "(" + typesOnly + ")").trim();
    }

    /** Devuelve los modificadores del ejecutable concreto. */
    private static Set<ModifierKind> modifiersOf(CtExecutable<?> executable) {
        if (executable instanceof CtMethod<?> method) {
            return method.getModifiers();
        }
        if (executable instanceof CtConstructor<?> constructor) {
            return constructor.getModifiers();
        }
        return Set.of();
    }

    /** Devuelve el cuerpo del ejecutable, o {@code null} si no tiene. */
    private static CtBlock<?> body(CtExecutable<?> executable) {
        if (executable instanceof CtMethod<?> method) {
            return method.getBody();
        }
        if (executable instanceof CtConstructor<?> constructor) {
            return constructor.getBody();
        }
        return null;
    }

    /**
     * Texto del tipo: rebanado del fuente si hay posicion valida, si no la
     * representacion de Spoon normalizada (sin {@code java.lang.}).
     */
    public static String typeText(CtTypeReference<?> reference, SourceCache.SourceFile sourceFile) {
        if (reference == null) {
            return "unknownType";
        }
        // 1) Intento preferente: texto literal del fuente.
        try {
            SourcePosition position = reference.getPosition();
            if (sourceFile != null && position != null && position.isValidPosition()) {
                String slice = sourceFile.sliceColumns(position.getLine(), position.getColumn(),
                        position.getEndLine(), position.getEndColumn());
                String compact = compactTypeText(slice);
                if (!compact.isEmpty()) {
                    return compact;
                }
            }
        } catch (RuntimeException ex) {
            // 2) Una posicion invalida o un tipo sintetico no deben romper el analisis.
            return compactTypeText(fallbackText(reference));
        }
        return compactTypeText(fallbackText(reference));
    }

    /** Texto de respaldo: representacion de Spoon sin calificadores de java.lang. */
    private static String fallbackText(CtTypeReference<?> reference) {
        try {
            return reference.toString().replace("java.lang.", "");
        } catch (RuntimeException ex) {
            return "unknownType";
        }
    }

    /**
     * Compacta el texto de un tipo para que sea comparable con la salida de
     * tree-sitter: sin espacios alrededor de {@code <}, {@code >}, {@code ,},
     * {@code [} y {@code ]}, y con espacios internos colapsados.
     */
    public static String compactTypeText(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.replaceAll("\\s+", " ").trim();
        // 1) Se eliminan los espacios decorativos en los separadores estructurales.
        text = text.replaceAll("\\s*<\\s*", "<");
        text = text.replaceAll("\\s*>\\s*", ">");
        text = text.replaceAll("\\s*,\\s*", ",");
        text = text.replaceAll("\\s*\\[\\s*", "[");
        text = text.replaceAll("\\s*\\]\\s*", "]");
        // 2) Anotaciones de tipo: "@Nullable String" -> "@NullableString" (paridad con tree-sitter).
        text = text.replaceAll("@([A-Za-z0-9_$.]+)\\s+", "@$1");
        return text.trim();
    }

    /** Convierte una referencia de Spoon en {@code TypeRef} del contrato JSON. */
    public static TypeRef toTypeRef(CtTypeReference<?> reference) {
        if (reference == null) {
            return null;
        }
        String qualified;
        String simple;
        try {
            qualified = reference.getQualifiedName();
            simple = reference.getSimpleName();
        } catch (RuntimeException ex) {
            return new TypeRef("unknownType", "unknownType", false, false);
        }
        return new TypeRef(qualified, simple, isResolved(reference), false);
    }

    /** Indica si el tipo esta resuelto, sin propagar excepciones de Spoon. */
    public static boolean isResolved(CtTypeReference<?> reference) {
        if (reference == null) {
            return false;
        }
        try {
            return reference.getDeclaration() != null;
        } catch (RuntimeException ex) {
            // 1) En no-classpath getDeclaration puede fallar; se considera no resuelto.
            return false;
        }
    }
}
