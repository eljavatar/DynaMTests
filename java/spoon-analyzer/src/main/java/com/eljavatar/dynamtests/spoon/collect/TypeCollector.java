package com.eljavatar.dynamtests.spoon.collect;

import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.FieldEntry;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.FileEntry;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.MethodEntry;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.TypeEntry;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.TypeRef;
import com.eljavatar.dynamtests.spoon.report.AnalysisReport;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import spoon.reflect.CtModel;
import spoon.reflect.cu.SourcePosition;
import spoon.reflect.declaration.CtAnnotationType;
import spoon.reflect.declaration.CtConstructor;
import spoon.reflect.declaration.CtEnum;
import spoon.reflect.declaration.CtField;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.declaration.CtType;
import spoon.reflect.declaration.CtTypeMember;
import spoon.reflect.declaration.ModifierKind;
import spoon.reflect.reference.CtTypeReference;

/**
 * Coleccion de tipos por archivo.
 *
 * <p>Cubre el punto (b) del encargo: <b>todas</b> las clases declaradas por
 * archivo, incluidas las anidadas. Se incluyen tipos anonimos? No: no tienen
 * nombre estable ni cabecera declarativa, de modo que sus invocaciones se
 * contabilizan en el ejecutable contenedor y se documenta la exclusion.</p>
 */
public final class TypeCollector {

    /** Orden canonico de modificadores, para que el JSON sea estable entre JVM. */
    private static final List<String> MODIFIER_ORDER = List.of(
            "public", "protected", "private", "abstract", "default", "static", "final",
            "transient", "volatile", "synchronized", "native", "strictfp", "sealed", "non-sealed");

    /** Raiz del repositorio. */
    private final Path root;
    /** Cache de fuentes. */
    private final SourceCache sources;
    /** Acumulador de estadisticas y diagnosticos. */
    private final AnalysisReport report;

    /** Construye el collector. */
    public TypeCollector(Path root, SourceCache sources, AnalysisReport report) {
        this.root = root;
        this.sources = sources;
        this.report = report;
    }

    /**
     * Construye las entradas de archivo para un modelo (o bloque de archivos).
     *
     * @param model modelo de Spoon ya construido
     * @param chunk archivos que se pidieron a Spoon en este modelo
     * @param tolerantAttempt si el intento descarto archivos invalidos
     * @return archivos ordenados por ruta, con sus tipos ordenados por declaracion
     */
    public List<FileEntry> collect(CtModel model, List<Path> chunk, boolean tolerantAttempt) {
        Map<String, FileEntry> byPath = new LinkedHashMap<>();
        for (Path file : chunk) {
            String relative = sources.relative(file);
            if (relative == null) {
                continue;
            }
            FileEntry entry = new FileEntry();
            entry.path = relative;
            byPath.put(relative, entry);
        }

        // 1) Primera pasada: tipos relevantes y conjunto de tipos del proyecto
        //    (necesario para clasificar invocaciones como PROJECT vs EXTERNAL).
        List<CtType<?>> relevant = new ArrayList<>();
        Set<String> projectTypes = new LinkedHashSet<>();
        for (CtType<?> type : model.getAllTypes()) {
            if (isIgnored(type)) {
                continue;
            }
            SourcePosition position = type.getPosition();
            SourceCache.SourceFile sourceFile = sources.get(position.getFile());
            if (sourceFile == null) {
                continue;
            }
            relevant.add(type);
            projectTypes.add(type.getQualifiedName());
        }

        // 2) Segunda pasada: construccion de las entradas.
        InvocationResolver resolver = new InvocationResolver(report, projectTypes);
        Map<String, String> packages = new HashMap<>();
        for (CtType<?> type : relevant) {
            SourceCache.SourceFile sourceFile = sources.get(type.getPosition().getFile());
            if (sourceFile == null) {
                continue;
            }
            FileEntry fileEntry = byPath.computeIfAbsent(sourceFile.relativePath(), path -> {
                FileEntry created = new FileEntry();
                created.path = path;
                return created;
            });
            fileEntry.types.add(toTypeEntry(type, sourceFile, resolver, packages));
        }

        // 3) Orden determinista y numeracion de declaracion.
        List<FileEntry> files = new ArrayList<>(byPath.values());
        files.sort(Comparator.comparing(file -> file.path));
        for (FileEntry file : files) {
            file.types.sort(Comparator
                    .comparingInt((TypeEntry type) -> type.sourceStartLine)
                    .thenComparingInt(type -> type.sourceStartColumn)
                    .thenComparing(type -> type.qualifiedName));
            int order = 0;
            for (TypeEntry type : file.types) {
                type.declarationOrder = order++;
                if (type.enclosingType == null) {
                    file.topLevelTypes.add(type.qualifiedName);
                }
            }
            file.declaredTypeCount = file.types.size();
            file.packageName = packages.getOrDefault(file.path, "");
            // 4) Estado de parseo: un archivo sin tipos o no entro al modelo o fallo al parsear.
            if (!file.types.isEmpty()) {
                file.parseStatus = "OK";
            } else if (isPackageInfo(file.path)) {
                file.parseStatus = "OK";
            } else if (tolerantAttempt) {
                file.parseStatus = "SYNTAX_ERROR_DROPPED";
                report.addDiagnostic("ERROR", "SYNTAX_ERROR", file.path, -1, -1,
                        "file not present in the Spoon model (syntax error or unsupported construct)");
            } else {
                file.parseStatus = "NOT_IN_MODEL";
                report.addDiagnostic("WARNING", "NOT_IN_MODEL", file.path, -1, -1,
                        "file produced no types in the Spoon model");
            }
        }
        return files;
    }

    /** Descarta tipos anonimos, sinteticos o sin posicion valida en el repositorio. */
    private boolean isIgnored(CtType<?> type) {
        try {
            if (type == null || type.isAnonymous() || type.getSimpleName() == null || type.getSimpleName().isEmpty()) {
                return true;
            }
            SourcePosition position = type.getPosition();
            return position == null || !position.isValidPosition() || position.getFile() == null;
        } catch (RuntimeException ex) {
            return true;
        }
    }

    /** Construye la entrada de un tipo concreto. */
    private TypeEntry toTypeEntry(CtType<?> type, SourceCache.SourceFile sourceFile,
                                  InvocationResolver resolver, Map<String, String> packages) {
        TypeEntry entry = new TypeEntry();
        entry.file = sourceFile.relativePath();
        entry.qualifiedName = type.getQualifiedName();
        entry.simpleName = type.getSimpleName();
        entry.kind = kindOf(type);
        entry.isNested = type.getDeclaringType() != null;
        entry.enclosingType = entry.isNested ? type.getDeclaringType().getQualifiedName() : null;
        entry.modifiers.addAll(modifiersOf(type.getModifiers()));
        entry.isInner = entry.isNested && !entry.modifiers.contains("static")
                && !"INTERFACE".equals(entry.kind) && !"ENUM".equals(entry.kind)
                && !"ANNOTATION".equals(entry.kind);
        entry.typeParameters.addAll(typeParametersOf(type));

        // 1) Herencia: superclase e interfaces del propio tipo.
        CtTypeReference<?> superclass = type.getSuperclass();
        entry.superclass = superclass == null ? null : SignatureBuilder.toTypeRef(superclass);
        if (entry.superclass != null && "ENUM".equals(entry.kind)
                && entry.superclass.qualifiedName().startsWith("java.lang.Enum")) {
            entry.superclass = new TypeRef(entry.superclass.qualifiedName(), entry.superclass.simpleName(),
                    entry.superclass.resolved(), true);
        }
        noteTypeRef(entry.superclass);

        List<CtTypeReference<?>> interfaces = new ArrayList<>(type.getSuperInterfaces());
        interfaces.sort(Comparator.comparing(CtTypeReference::getQualifiedName));
        for (CtTypeReference<?> interfaceReference : interfaces) {
            TypeRef reference = SignatureBuilder.toTypeRef(interfaceReference);
            entry.interfaces.add(reference);
            noteTypeRef(reference);
        }

        // 2) Firma textual de la cabecera (fuente) con respaldo reconstruido.
        entry.signature = SourceFragmentExtractor.typeHeader(type, sourceFile);
        if (entry.signature.isEmpty()) {
            entry.signature = fallbackSignature(entry);
        }

        // 3) Posiciones de la declaracion.
        SourcePosition position = type.getPosition();
        if (position != null && position.isValidPosition()) {
            entry.sourceStartLine = position.getLine();
            entry.sourceEndLine = position.getEndLine();
            entry.sourceStartColumn = position.getColumn();
        }

        // 4) Campos: se conserva el texto exacto para que el adaptador reconstruya original_string.
        for (CtField<?> field : type.getFields()) {
            String typeText = SignatureBuilder.typeText(field.getType(), sourceFile);
            List<String> modifiers = modifiersOf(field.getModifiers());
            String originalString = originalString(field, sourceFile);
            FieldEntry fieldEntry = new FieldEntry(field.getSimpleName(), typeText,
                    SignatureBuilder.isResolved(field.getType()), modifiers,
                    field.getModifiers().contains(ModifierKind.STATIC), originalString);
            entry.fields.add(fieldEntry);
            if (!fieldEntry.typeResolved()) {
                report.stats().typesUnresolved++;
            }
        }

        // 5) Miembros declarados: constructores y metodos se recorren en el orden de
        //    declaracion que entrega Spoon (que coincide con el orden del fuente).
        for (CtTypeMember member : type.getTypeMembers()) {
            if (member instanceof CtConstructor<?> constructor) {
                MethodEntry method = new MethodEntry();
                SignatureBuilder.fill(constructor, method, sourceFile);
                SourceFragmentExtractor.attachBody(method, constructor.getPosition(), sourceFile);
                resolver.resolve(constructor, method, entry.qualifiedName);
                entry.constructors.add(method);
            } else if (member instanceof CtMethod<?> method) {
                MethodEntry methodEntry = new MethodEntry();
                SignatureBuilder.fill(method, methodEntry, sourceFile);
                SourceFragmentExtractor.attachBody(methodEntry, method.getPosition(), sourceFile);
                resolver.resolve(method, methodEntry, entry.qualifiedName);
                entry.methods.add(methodEntry);
            }
        }

        // 7) Paquete del archivo (se comparte entre tipos del mismo archivo).
        packages.putIfAbsent(sourceFile.relativePath(), packageName(type));
        return entry;
    }

    /** Texto exacto de la declaracion de un campo (o reconstruido si no hay posicion). */
    private String originalString(CtField<?> field, SourceCache.SourceFile sourceFile) {
        SourcePosition position = field.getPosition();
        if (position != null && position.isValidPosition()) {
            String slice = sourceFile.sliceLines(position.getLine(), position.getEndLine());
            if (!slice.isEmpty()) {
                return slice;
            }
        }
        // 1) Respaldo: reconstruccion con el mismo formato que ClassParser.
        StringBuilder builder = new StringBuilder();
        for (String modifier : modifiersOf(field.getModifiers())) {
            builder.append(modifier).append(' ');
        }
        builder.append(SignatureBuilder.typeText(field.getType(), sourceFile)).append(' ')
                .append(field.getSimpleName()).append(';');
        return builder.toString();
    }

    /** Nombre del paquete declarado por un tipo ({@code ""} para el paquete por defecto). */
    private static String packageName(CtType<?> type) {
        try {
            if (type.getPackage() == null || type.getPackage().isUnnamedPackage()) {
                return "";
            }
            return type.getPackage().getQualifiedName();
        } catch (RuntimeException ex) {
            return "";
        }
    }

    /** Tipo de declaracion segun el metamodelo de Spoon, sin acoplarse a clases opcionales. */
    private static String kindOf(CtType<?> type) {
        if (type instanceof CtEnum) {
            return "ENUM";
        }
        if (type instanceof CtAnnotationType) {
            return "ANNOTATION";
        }
        if (type.isInterface()) {
            return "INTERFACE";
        }
        if (type.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT).contains("record")) {
            return "RECORD";
        }
        return "CLASS";
    }

    /** Modificadores normalizados y ordenados de forma canonica. */
    private static List<String> modifiersOf(Set<ModifierKind> modifiers) {
        List<String> names = new ArrayList<>();
        for (ModifierKind modifier : modifiers) {
            names.add(modifier.name().toLowerCase(java.util.Locale.ROOT));
        }
        names.sort(Comparator.comparingInt(name -> {
            int index = MODIFIER_ORDER.indexOf(name);
            return index < 0 ? MODIFIER_ORDER.size() : index;
        }));
        return names;
    }

    /** Nombres de los parametros de tipo formales del tipo. */
    private static List<String> typeParametersOf(CtType<?> type) {
        List<String> names = new ArrayList<>();
        try {
            for (var parameter : type.getFormalCtTypeParameters()) {
                names.add(parameter.getSimpleName());
            }
        } catch (RuntimeException ex) {
            // 1) Un tipo sin parametros formales o un metamodelo incompleto no es un error.
            return List.of();
        }
        return names;
    }

    /** Cabecera reconstruida cuando el fuente no esta disponible. */
    private static String fallbackSignature(TypeEntry entry) {
        StringBuilder builder = new StringBuilder();
        if (!entry.modifiers.isEmpty()) {
            builder.append(String.join(" ", entry.modifiers)).append(' ');
        }
        builder.append(switch (entry.kind) {
            case "INTERFACE" -> "interface";
            case "ENUM" -> "enum";
            case "ANNOTATION" -> "@interface";
            case "RECORD" -> "record";
            default -> "class";
        }).append(' ').append(entry.simpleName);
        if (!entry.typeParameters.isEmpty()) {
            builder.append('<').append(String.join(", ", entry.typeParameters)).append('>');
        }
        if (entry.superclass != null && !entry.superclass.implicit()) {
            builder.append(" extends ").append(entry.superclass.simpleName());
        }
        if (!entry.interfaces.isEmpty()) {
            builder.append("INTERFACE".equals(entry.kind) ? " extends " : " implements ");
            builder.append(String.join(", ", entry.interfaces.stream().map(TypeRef::simpleName).toList()));
        }
        return builder.toString();
    }

    /** Incrementa el contador de tipos no resueltos. */
    private void noteTypeRef(TypeRef reference) {
        if (reference != null && !reference.resolved()) {
            report.stats().typesUnresolved++;
        }
    }

    /** Linea inicial de un miembro, tolerante a posiciones invalidas. */
    private static int startLine(spoon.reflect.declaration.CtElement element) {
        SourcePosition position = element.getPosition();
        return position != null && position.isValidPosition() ? position.getLine() : Integer.MAX_VALUE;
    }

    /** Indica si el archivo es un {@code package-info.java}. */
    private static boolean isPackageInfo(String path) {
        return path.endsWith("package-info.java");
    }

    /** Raiz usada por el collector (expuesta para diagnosticos). */
    public Path root() {
        return root;
    }
}
