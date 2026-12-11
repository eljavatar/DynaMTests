package com.eljavatar.dynamtests.spoon.model;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Documento JSON de salida (schema {@value #SCHEMA_VERSION}).
 *
 * <p>Todas las piezas del documento viven aqui como tipos anidados para que el
 * contrato sea un unico archivo auditables: cualquier cambio de clave visible
 * para {@code spoon_adapters.py} ocurre en este archivo y en ningun otro.</p>
 *
 * <p>Los mapas se construyen con {@link LinkedHashMap} para que el orden de
 * campos sea estable; el orden de las listas lo garantizan los collectors.</p>
 */
public final class AnalysisDocument {

    /** Version del contrato JSON. Cambiar el major rompe a los consumidores. */
    public static final String SCHEMA_VERSION = "1.0.0";

    /** Version del analizador, alineada con {@code pom.xml}. */
    public static final String GENERATOR_VERSION = "1.0.0";

    /** Constructor privado: la clase es un contenedor del contrato. */
    private AnalysisDocument() {
    }

    /**
     * Referencia a un tipo.
     *
     * @param qualifiedName nombre calificado devuelto por Spoon
     * @param simpleName nombre simple tal como aparece en el fuente cuando se conoce
     * @param resolved {@code true} si el tipo esta en el modelo o en el JDK
     * @param implicit {@code true} para supertipos sinteticos (Object, Enum)
     */
    public record TypeRef(String qualifiedName, String simpleName, boolean resolved, boolean implicit) {

        /** Construye la representacion JSON. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("qualified_name", qualifiedName);
            map.put("simple_name", simpleName);
            map.put("resolved", resolved);
            map.put("implicit", implicit);
            return map;
        }
    }

    /**
     * Referencia simple usada para accesos a campo, referencias de metodo,
     * instanciaciones y variables locales.
     *
     * @param name nombre del elemento
     * @param type tipo textual del elemento ({@code null} si no se pudo inferir)
     * @param resolved {@code true} si el tipo fue resuelto
     */
    public record SimpleRef(String name, String type, boolean resolved) {

        /** Construye la representacion JSON. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("name", name);
            map.put("type", type);
            map.put("resolved", resolved);
            return map;
        }
    }

    /**
     * Campo declarado.
     *
     * @param name nombre de la variable
     * @param type tipo textual tal como aparece en el fuente
     * @param typeResolved si el tipo fue resuelto
     * @param modifiers modificadores en orden de declaracion
     * @param isStatic si el campo es estatico
     * @param originalString texto exacto de la declaracion mas el punto y coma
     */
    public record FieldEntry(String name, String type, boolean typeResolved, List<String> modifiers,
                             boolean isStatic, String originalString) {

        /** Construye la representacion JSON. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("name", name);
            map.put("type", type);
            map.put("type_resolved", typeResolved);
            map.put("modifiers", modifiers);
            map.put("is_static", isStatic);
            map.put("original_string", originalString);
            return map;
        }
    }

    /**
     * Parametro formal.
     *
     * @param name nombre del parametro
     * @param type tipo textual
     * @param typeSource {@code SOURCE} si el texto se rebalano del archivo, {@code REFERENCE} si vino de Spoon
     * @param resolved si el tipo fue resuelto
     * @param varargs si es varargs
     */
    public record ParamEntry(String name, String type, String typeSource, boolean resolved, boolean varargs) {

        /** Construye la representacion JSON. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("name", name);
            map.put("type", type);
            map.put("type_source", typeSource);
            map.put("resolved", resolved);
            map.put("varargs", varargs);
            return map;
        }
    }

    /**
     * Invocacion de metodo o constructor.
     *
     * @param name nombre invocado
     * @param argumentTypes tipos textuales de los argumentos
     * @param targetType tipo del receptor ({@code null} si no se pudo inferir)
     * @param declaringType tipo que declara el metodo invocado ({@code null} si no se resolvio)
     * @param resolvedSignature firma resuelta {@code name(argTypes)} ({@code null} si no se resolvio)
     * @param isStatic si la invocacion es a un metodo estatico
     * @param onField campo del receptor cuando la invocacion es {@code this.campo.metodo()}
     * @param resolution {@code INTERNAL | PROJECT | EXTERNAL | UNRESOLVED}
     * @param confidence {@code EXACT | INFERRED | UNKNOWN}
     * @param line linea 1-based (o -1)
     * @param column columna 1-based (o -1)
     */
    public record InvocationEntry(String name, List<String> argumentTypes, TypeRef targetType,
                                  String declaringType, String resolvedSignature, boolean isStatic,
                                  String onField, String resolution, String confidence,
                                  int line, int column) {

        /** Construye la representacion JSON. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("name", name);
            map.put("argument_types", argumentTypes);
            map.put("target_type", targetType == null ? null : targetType.toMap());
            map.put("declaring_type", declaringType);
            map.put("resolved_signature", resolvedSignature);
            map.put("is_static", isStatic);
            map.put("on_field", onField);
            map.put("resolution", resolution);
            map.put("confidence", confidence);
            map.put("line", line);
            map.put("column", column);
            return map;
        }
    }

    /**
     * Metodo o constructor declarado.
     *
     * <p>Es un POJO mutable porque lo construyen varias fases (firmas, cuerpos e
     * invocaciones) y clonarlo entre fases solo agregaria copias defensivas.</p>
     */
    public static final class MethodEntry {
        /** Nombre simple del metodo o constructor. */
        public String name = "";
        /** {@code METHOD} o {@code CONSTRUCTOR}. */
        public String kind = "METHOD";
        /** Si es constructor. */
        public boolean isConstructor;
        /** Modificadores en orden de declaracion. */
        public final List<String> modifiers = new ArrayList<>();
        /** Anotaciones declaradas (nombre simple), en orden de declaracion. */
        public final List<String> annotations = new ArrayList<>();
        /** Si es estatico. */
        public boolean isStatic;
        /** Si es abstracto o pertenece a una interfaz sin cuerpo. */
        public boolean isAbstract;
        /** Si es varargs. */
        public boolean isVarargs;
        /** Tipo de retorno ({@code null} para constructores). */
        public TypeRef returnType;
        /** Parametros formales. */
        public final List<ParamEntry> parameters = new ArrayList<>();
        /** Tipos de los parametros, en orden. */
        public final List<String> parameterTypes = new ArrayList<>();
        /** Firma corta {@code nombre(tipos)}. */
        public String signature = "";
        /** Declaracion completa con modificadores y nombres de parametro. */
        public String fullSignature = "";
        /** Declaracion completa con tipos de parametro pero sin nombres. */
        public String fullSignatureParameters = "";
        /** Si el cuerpo fue localizado en el fuente. */
        public boolean bodyPresent;
        /** Linea inicial de la declaracion (1-based, -1 si desconocida). */
        public int bodyStartLine = -1;
        /** Linea final de la declaracion (1-based, -1 si desconocida). */
        public int bodyEndLine = -1;
        /** SHA-1 del texto del cuerpo segun el analizador (para verificar el rebanado en Python). */
        public String bodySha1;
        /** Invocaciones contenidas. */
        public final List<InvocationEntry> invocations = new ArrayList<>();
        /** Accesos a campo contenidos. */
        public final List<SimpleRef> fieldAccesses = new ArrayList<>();
        /** Referencias de metodo ({@code ::}). */
        public final List<SimpleRef> methodReferences = new ArrayList<>();
        /** Tipos instanciados con {@code new}. */
        public final List<SimpleRef> instantiatedTypes = new ArrayList<>();
        /** Variables locales declaradas. */
        public final List<SimpleRef> localVariables = new ArrayList<>();

        /** Construye la representacion JSON. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("name", name);
            map.put("kind", kind);
            map.put("is_constructor", isConstructor);
            map.put("modifiers", List.copyOf(modifiers));
            map.put("annotations", List.copyOf(annotations));
            map.put("is_static", isStatic);
            map.put("is_abstract", isAbstract);
            map.put("is_varargs", isVarargs);
            map.put("return_type", returnType == null ? null : returnType.toMap());
            map.put("parameters", parameters.stream().map(ParamEntry::toMap).toList());
            map.put("parameter_types", List.copyOf(parameterTypes));
            map.put("signature", signature);
            map.put("full_signature", fullSignature);
            map.put("full_signature_parameters", fullSignatureParameters);
            map.put("body_present", bodyPresent);
            map.put("body_start_line", bodyStartLine);
            map.put("body_end_line", bodyEndLine);
            map.put("body_sha1", bodySha1);
            map.put("invocations", invocations.stream().map(InvocationEntry::toMap).toList());
            map.put("field_accesses", fieldAccesses.stream().map(SimpleRef::toMap).toList());
            map.put("method_references", methodReferences.stream().map(SimpleRef::toMap).toList());
            map.put("instantiated_types", instantiatedTypes.stream().map(SimpleRef::toMap).toList());
            map.put("local_variables", localVariables.stream().map(SimpleRef::toMap).toList());
            return map;
        }
    }

    /** Tipo declarado (clase, interfaz, enum, anotacion o record). */
    public static final class TypeEntry {
        /** Nombre calificado. */
        public String qualifiedName = "";
        /** Nombre simple. */
        public String simpleName = "";
        /** {@code CLASS | INTERFACE | ENUM | ANNOTATION | RECORD}. */
        public String kind = "CLASS";
        /** Orden de declaracion dentro del archivo (por offset del fuente). */
        public int declarationOrder;
        /** Si el tipo esta anidado en otro. */
        public boolean isNested;
        /** Si el tipo anidado no es estatico (inner class). */
        public boolean isInner;
        /** Nombre calificado del tipo contenedor ({@code null} si es de primer nivel). */
        public String enclosingType;
        /** Modificadores en orden de declaracion. */
        public final List<String> modifiers = new ArrayList<>();
        /** Parametros de tipo formales ({@code T}, {@code K}, ...). */
        public final List<String> typeParameters = new ArrayList<>();
        /** Superclase ({@code null} si no declara). */
        public TypeRef superclass;
        /** Interfaces implementadas o extendidas. */
        public final List<TypeRef> interfaces = new ArrayList<>();
        /** Firma textual de la cabecera de declaracion. */
        public String signature = "";
        /** Linea inicial de la declaracion (1-based). */
        public int sourceStartLine = -1;
        /** Linea final de la declaracion (1-based). */
        public int sourceEndLine = -1;
        /** Columna inicial de la declaracion (1-based); solo se usa para ordenar, no se serializa. */
        public int sourceStartColumn = -1;
        /** Tipos del proyecto que heredan de este tipo. */
        public final List<String> subtypesInProject = new ArrayList<>();
        /** Supertipos del proyecto de los que hereda este tipo. */
        public final List<String> supertypesInProject = new ArrayList<>();
        /** Campos declarados. */
        public final List<FieldEntry> fields = new ArrayList<>();
        /** Constructores declarados. */
        public final List<MethodEntry> constructors = new ArrayList<>();
        /** Metodos declarados. */
        public final List<MethodEntry> methods = new ArrayList<>();
        /** Ruta relativa del archivo que declara el tipo. */
        public String file = "";

        /** Construye la representacion JSON. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("qualified_name", qualifiedName);
            map.put("simple_name", simpleName);
            map.put("kind", kind);
            map.put("declaration_order", declarationOrder);
            map.put("is_nested", isNested);
            map.put("is_inner", isInner);
            map.put("enclosing_type", enclosingType);
            map.put("modifiers", List.copyOf(modifiers));
            map.put("type_parameters", List.copyOf(typeParameters));
            map.put("superclass", superclass == null ? null : superclass.toMap());
            map.put("interfaces", interfaces.stream().map(TypeRef::toMap).toList());
            map.put("signature", signature);
            map.put("source_start_line", sourceStartLine);
            map.put("source_end_line", sourceEndLine);
            map.put("subtypes_in_project", List.copyOf(subtypesInProject));
            map.put("supertypes_in_project", List.copyOf(supertypesInProject));
            map.put("fields", fields.stream().map(FieldEntry::toMap).toList());
            map.put("constructors", constructors.stream().map(MethodEntry::toMap).toList());
            map.put("methods", methods.stream().map(MethodEntry::toMap).toList());
            return map;
        }
    }

    /** Archivo analizado. */
    public static final class FileEntry {
        /** Ruta relativa POSIX desde la raiz del repositorio. */
        public String path = "";
        /** Paquete declarado ({@code ""} para el paquete por defecto). */
        public String packageName = "";
        /** {@code OK | NOT_IN_MODEL | SYNTAX_ERROR_DROPPED | IO_ERROR}. */
        public String parseStatus = "OK";
        /** Cuantos tipos declara el archivo (incluye anidados). */
        public int declaredTypeCount;
        /** Tipos de primer nivel, en orden de declaracion. */
        public final List<String> topLevelTypes = new ArrayList<>();
        /** Tipos declarados, en orden de declaracion (incluye anidados). */
        public final List<TypeEntry> types = new ArrayList<>();

        /** Construye la representacion JSON. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("path", path);
            map.put("package", packageName);
            map.put("parse_status", parseStatus);
            map.put("declared_type_count", declaredTypeCount);
            map.put("top_level_types", List.copyOf(topLevelTypes));
            map.put("types", types.stream().map(TypeEntry::toMap).toList());
            return map;
        }
    }

    /** Diagnostico del analisis. */
    public record DiagnosticEntry(String severity, String kind, String file, int line, int column, String message) {

        /** Construye la representacion JSON. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("severity", severity);
            map.put("kind", kind);
            map.put("file", file);
            map.put("line", line);
            map.put("column", column);
            map.put("message", message);
            return map;
        }
    }

    /** Contadores globales del analisis. */
    public static final class Stats {
        /** Archivos descubiertos por el scanner. */
        public int filesScanned;
        /** Archivos presentes en el modelo de Spoon. */
        public int filesParsed;
        /** Archivos descartados (sintaxis invalida o no incorporados al modelo). */
        public int filesDropped;
        /** Archivos omitidos por tamano. */
        public int filesSkippedTooLarge;
        /** Archivos omitidos por {@code --max-files}. */
        public int filesTruncatedByLimit;
        /** Tipos declarados (incluye anidados). */
        public int types;
        /** Metodos (excluye constructores). */
        public int methods;
        /** Constructores. */
        public int constructors;
        /** Invocaciones detectadas. */
        public int invocationsTotal;
        /** Invocaciones con tipo declarante resuelto. */
        public int invocationsResolved;
        /** Invocaciones sin tipo declarante resuelto. */
        public int invocationsUnresolved;
        /** Tipos referenciados que no se pudieron resolver. */
        public int typesUnresolved;

        /** Construye la representacion JSON. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("files_scanned", filesScanned);
            map.put("files_parsed", filesParsed);
            map.put("files_dropped", filesDropped);
            map.put("files_skipped_too_large", filesSkippedTooLarge);
            map.put("files_truncated_by_limit", filesTruncatedByLimit);
            map.put("types", types);
            map.put("methods", methods);
            map.put("constructors", constructors);
            map.put("invocations_total", invocationsTotal);
            map.put("invocations_resolved", invocationsResolved);
            map.put("invocations_unresolved", invocationsUnresolved);
            map.put("types_unresolved", typesUnresolved);
            return map;
        }
    }

    /**
     * Entorno de ejecucion y decision de compliance.
     *
     * @param runtimeJavaVersion version mayor del runtime
     * @param runtimeJavaVersionString cadena completa de {@code java.version}
     * @param runtimeVendor vendedor del JDK
     * @param complianceRequested valor de {@code --compliance}
     * @param complianceEffective nivel con el que se construyo el modelo
     * @param complianceSource origen de la deteccion
     * @param complianceEvidence evidencia textual de la deteccion
     * @param candidates niveles planificados
     * @param noClasspath si se uso el modo tolerante de classpath
     * @param ignoreSyntaxErrors si el intento ganador descarto archivos invalidos
     * @param encoding charset usado por Spoon
     * @param spoonVersion version de Spoon embebida
     * @param attempts resultados de cada intento
     */
    public record EnvironmentInfo(int runtimeJavaVersion, String runtimeJavaVersionString, String runtimeVendor,
                                  String complianceRequested, int complianceEffective, String complianceSource,
                                  String complianceEvidence, List<Integer> candidates, boolean noClasspath,
                                  boolean ignoreSyntaxErrors, String encoding, String spoonVersion,
                                  List<Map<String, Object>> attempts) {

        /** Construye la representacion JSON. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("runtime_java_version", runtimeJavaVersion);
            map.put("runtime_java_version_string", runtimeJavaVersionString);
            map.put("runtime_java_vendor", runtimeVendor);
            map.put("compliance_level_requested", complianceRequested);
            map.put("compliance_level_effective", complianceEffective);
            map.put("compliance_level_source", complianceSource);
            map.put("compliance_level_evidence", complianceEvidence);
            map.put("compliance_candidates", candidates);
            map.put("no_classpath", noClasspath);
            map.put("ignore_syntax_errors", ignoreSyntaxErrors);
            map.put("encoding", encoding);
            map.put("spoon_version", spoonVersion);
            map.put("attempts", attempts);
            return map;
        }
    }

    /**
     * Ensambla el documento completo con orden de claves fijo.
     *
     * @param environment entorno y compliance
     * @param projectName nombre del directorio del proyecto
     * @param root raiz del repositorio (se serializa como {@code "."})
     * @param stats contadores globales
     * @param diagnostics diagnosticos acumulados
     * @param files archivos en orden de ruta
     * @param index bloque de indices globales
     * @return mapa listo para serializar
     */
    public static Map<String, Object> build(EnvironmentInfo environment, String projectName, Path root,
                                            Stats stats, List<DiagnosticEntry> diagnostics,
                                            List<FileEntry> files, Map<String, Object> index) {
        Map<String, Object> document = new LinkedHashMap<>();
        // 1) Version del contrato y del generador: lo primero que valida el consumidor.
        document.put("schema_version", SCHEMA_VERSION);
        Map<String, Object> generator = new LinkedHashMap<>();
        generator.put("name", "spoon-analyzer");
        generator.put("version", GENERATOR_VERSION);
        generator.put("spoon_version", environment.spoonVersion());
        document.put("generator", generator);
        // 2) Entorno: JDK, compliance efectivo, charset e intentos.
        document.put("environment", environment.toMap());
        // 3) Repositorio: la ruta absoluta no se propaga; solo el nombre y el conteo.
        Map<String, Object> repo = new LinkedHashMap<>();
        repo.put("root", ".");
        repo.put("project_name", projectName);
        repo.put("requested_path", root.toString());
        repo.put("files_scanned", stats.filesScanned);
        document.put("repo", repo);
        // 4) Estadisticas y diagnosticos.
        document.put("stats", stats.toMap());
        document.put("diagnostics", diagnostics.stream().map(DiagnosticEntry::toMap).toList());
        // 5) Archivos y tipos.
        document.put("files", files.stream().map(FileEntry::toMap).toList());
        // 6) Indices globales calculados tras recorrer el modelo.
        document.put("index", index);
        return document;
    }
}
