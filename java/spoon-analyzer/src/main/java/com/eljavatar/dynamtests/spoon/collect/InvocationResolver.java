package com.eljavatar.dynamtests.spoon.collect;

import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.InvocationEntry;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.MethodEntry;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.SimpleRef;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.TypeRef;
import com.eljavatar.dynamtests.spoon.report.AnalysisReport;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import spoon.reflect.code.CtConstructorCall;
import spoon.reflect.code.CtExecutableReferenceExpression;
import spoon.reflect.code.CtExpression;
import spoon.reflect.code.CtFieldAccess;
import spoon.reflect.code.CtInvocation;
import spoon.reflect.code.CtLocalVariable;
import spoon.reflect.code.CtTypeAccess;
import spoon.reflect.cu.SourcePosition;
import spoon.reflect.declaration.CtElement;
import spoon.reflect.declaration.CtExecutable;
import spoon.reflect.reference.CtExecutableReference;
import spoon.reflect.visitor.filter.TypeFilter;

/**
 * Resolucion de invocaciones, accesos a campo, referencias de metodo e
 * instanciaciones dentro de un ejecutable.
 *
 * <p>En modo no-classpath Spoon resuelve lo que puede y deja el resto como
 * referencias sin ligar. Aqui no se adivina: cada invocacion declara su
 * {@code resolution} ({@code INTERNAL}, {@code PROJECT}, {@code EXTERNAL} o
 * {@code UNRESOLVED}) y su {@code confidence}, de modo que el consumidor decide
 * si usa el dato o aplica su propia heuristica.</p>
 */
public final class InvocationResolver {

    /** Acumulador de estadisticas y diagnosticos. */
    private final AnalysisReport report;
    /** Nombres calificados de todos los tipos presentes en el modelo. */
    private final Set<String> projectTypes;

    /** Construye el resolver con el conjunto de tipos del proyecto. */
    public InvocationResolver(AnalysisReport report, Set<String> projectTypes) {
        this.report = report;
        this.projectTypes = Set.copyOf(projectTypes);
    }

    /**
     * Recorre un ejecutable y completa las colecciones del {@link MethodEntry}.
     *
     * @param executable metodo o constructor
     * @param method destino mutable
     * @param ownerQualified nombre calificado del tipo que declara el ejecutable
     */
    public void resolve(CtExecutable<?> executable, MethodEntry method, String ownerQualified) {
        // 1) Invocaciones: el dato central para mejorar el mapeo test -> focal.
        for (CtInvocation<?> invocation : safeElements(executable, CtInvocation.class)) {
            try {
                method.invocations.add(toInvocationEntry(invocation, ownerQualified));
            } catch (RuntimeException ex) {
                // 2) Una invocacion rara no debe perder el resto del metodo.
                report.addDiagnostic("WARNING", "INVOCATION_SKIPPED", method.name, -1, -1, ex.toString());
            }
        }

        // 3) Accesos a campo: soportan el contexto dinamico de la clase focal.
        for (CtFieldAccess<?> access : safeElements(executable, CtFieldAccess.class)) {
            try {
                String name = access.getVariable().getSimpleName();
                TypeRef type = SignatureBuilder.toTypeRef(access.getVariable().getType());
                method.fieldAccesses.add(new SimpleRef(name, type == null ? null : type.qualifiedName(),
                        type != null && type.resolved()));
            } catch (RuntimeException ex) {
                report.addDiagnostic("WARNING", "FIELD_ACCESS_SKIPPED", method.name, -1, -1, ex.toString());
            }
        }

        // 4) Referencias de metodo ({@code Tipo::metodo}).
        for (CtExecutableReferenceExpression<?, ?> reference : safeElements(executable,
                CtExecutableReferenceExpression.class)) {
            try {
                CtExecutableReference<?> executableReference = reference.getExecutable();
                TypeRef type = SignatureBuilder.toTypeRef(executableReference.getDeclaringType());
                method.methodReferences.add(new SimpleRef(executableReference.getSimpleName(),
                        type == null ? null : type.qualifiedName(), type != null && type.resolved()));
            } catch (RuntimeException ex) {
                report.addDiagnostic("WARNING", "METHOD_REFERENCE_SKIPPED", method.name, -1, -1, ex.toString());
            }
        }

        // 5) Instanciaciones con {@code new}.
        for (CtConstructorCall<?> call : safeElements(executable, CtConstructorCall.class)) {
            try {
                TypeRef type = SignatureBuilder.toTypeRef(call.getType());
                method.instantiatedTypes.add(new SimpleRef(type == null ? "" : type.simpleName(),
                        type == null ? null : type.qualifiedName(), type != null && type.resolved()));
            } catch (RuntimeException ex) {
                report.addDiagnostic("WARNING", "INSTANTIATION_SKIPPED", method.name, -1, -1, ex.toString());
            }
        }

        // 6) Variables locales: complementan el contexto dinamico del cuerpo.
        for (CtLocalVariable<?> variable : safeElements(executable, CtLocalVariable.class)) {
            try {
                TypeRef type = SignatureBuilder.toTypeRef(variable.getType());
                method.localVariables.add(new SimpleRef(variable.getSimpleName(),
                        type == null ? null : type.qualifiedName(), type != null && type.resolved()));
            } catch (RuntimeException ex) {
                report.addDiagnostic("WARNING", "LOCAL_VARIABLE_SKIPPED", method.name, -1, -1, ex.toString());
            }
        }
    }

    /** Devuelve los elementos de un tipo concreto sin propagar excepciones de Spoon. */
    private static <E extends CtElement> List<E> safeElements(CtExecutable<?> executable, Class<E> elementType) {
        try {
            return executable.getElements(new TypeFilter<>(elementType));
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    /** Convierte una invocacion de Spoon en la entrada del contrato JSON. */
    private InvocationEntry toInvocationEntry(CtInvocation<?> invocation, String ownerQualified) {
        // 1) Nombre y tipos de los argumentos (texto tal como esta escrito cuando se puede).
        CtExecutableReference<?> reference = invocation.getExecutable();
        String name = reference == null ? "<unknown>" : reference.getSimpleName();
        List<String> argumentTypes = new ArrayList<>();
        for (CtExpression<?> argument : invocation.getArguments()) {
            argumentTypes.add(argumentType(argument));
        }

        // 2) Tipo declarante: la senal fuerte de resolucion en no-classpath.
        TypeRef declaringRef = reference == null ? null : SignatureBuilder.toTypeRef(reference.getDeclaringType());
        String declaringType = declaringRef == null ? null : declaringRef.qualifiedName();

        // 3) Tipo del receptor (para invocaciones sobre expresiones o accesos estaticos).
        CtExpression<?> target = invocation.getTarget();
        TypeRef targetRef = null;
        if (target instanceof CtTypeAccess<?> typeAccess) {
            targetRef = SignatureBuilder.toTypeRef(typeAccess.getAccessedType());
        } else if (target != null) {
            targetRef = SignatureBuilder.toTypeRef(target.getType());
        }

        // 4) Campo receptor cuando la invocacion es de la forma this.campo.metodo().
        String onField = null;
        if (target instanceof CtFieldAccess<?> fieldAccess) {
            onField = "this." + fieldAccess.getVariable().getSimpleName();
        }

        // 5) Clasificacion de la resolucion y de la confianza.
        String resolution;
        if (declaringType != null) {
            if (declaringType.equals(ownerQualified)) {
                resolution = "INTERNAL";
            } else if (projectTypes.contains(declaringType)) {
                resolution = "PROJECT";
            } else {
                resolution = "EXTERNAL";
            }
        } else {
            resolution = "UNRESOLVED";
        }
        String confidence = declaringType != null ? "EXACT" : (targetRef != null ? "INFERRED" : "UNKNOWN");

        // 6) Firma resuelta: la de Spoon si existe, si no se compone con los tipos de argumento.
        String resolvedSignature;
        if (declaringType == null) {
            resolvedSignature = null;
        } else if (reference.getSignature() != null && !reference.getSignature().isBlank()) {
            resolvedSignature = SignatureBuilder.compactTypeText(reference.getSignature());
        } else {
            resolvedSignature = name + "(" + String.join(", ", argumentTypes) + ")";
        }

        // 7) Posicion, con tolerancia a posiciones invalidas.
        SourcePosition position = invocation.getPosition();
        int line = position != null && position.isValidPosition() ? position.getLine() : -1;
        int column = position != null && position.isValidPosition() ? position.getColumn() : -1;

        // 8) Contadores globales del contrato (invariante total = resueltas + no resueltas).
        report.stats().invocationsTotal++;
        if (declaringType == null) {
            report.stats().invocationsUnresolved++;
        } else {
            report.stats().invocationsResolved++;
        }

        return new InvocationEntry(name, List.copyOf(argumentTypes), targetRef, declaringType, resolvedSignature,
                reference != null && reference.isStatic(), onField, resolution, confidence, line, column);
    }

    /** Tipo textual de un argumento, con {@code unknownType} como ultimo recurso. */
    private static String argumentType(CtExpression<?> argument) {
        try {
            String text = SignatureBuilder.typeText(argument.getType(), null);
            return text == null || text.isBlank() ? "unknownType" : text;
        } catch (RuntimeException ex) {
            return "unknownType";
        }
    }

    /** Nombres de tipos del proyecto, util para pruebas y para diagnosticos. */
    public Set<String> projectTypes() {
        return new LinkedHashSet<>(projectTypes);
    }
}
