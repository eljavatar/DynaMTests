# DynaMTests v2 — Tarea 1: módulo auxiliar de análisis estático con Spoon

**Estado:** PLAN para aprobación (no se ha escrito código Java ni modificado ningún fuente del pipeline).
**Alcance:** integrar Spoon en modo *no-classpath* como capa auxiliar opt-in de la etapa 1 (`find + map`), sin alterar el formato de salida existente ni la línea base de pruebas (`73 passed, 5 xfailed`).
**Decisiones ya cerradas con el usuario:** Maven + JAR shaded versionado en `tools/spoon/` vía Git LFS.

---

## 0) Resumen ejecutivo

| Aspecto | Decisión |
|---|---|
| Runtime del analizador | **JDK 17 LTS** (Spoon 11.x exige ≥ 17). El JAR se compila con `maven.compiler.release=17` y funciona también en JDK 21/25. |
| Versión de Spoon | `fr.inria.gforge.spoon:spoon-core` **11.5.0** (stable, pineada; soporta `complianceLevel` de 1.4 a 25 según README del proyecto). |
| Nivel de lenguaje analizado | **No fijo**: `--compliance auto` detecta el nivel del repo (`pom.xml`, `build.gradle`, `.classpath`, `org.eclipse.jdt.core.prefs`) y aplica **cascada** `detectado → máximo soportado → tolerante con descarte de archivos**. Ver §3. |
| Modo de resolución | `setNoClasspath(true)` + `setIgnoreSyntaxErrors(true)` en el intento tolerante. Nunca se descarga ni se resuelve classpath de red. |
| Integración con Python | Módulo nuevo [`spoon_analyzer.py`](spoon_analyzer.py) (cliente CLI + caché + timeouts + taxonomía de errores) y [`spoon_adapters.py`](spoon_adapters.py) (adaptadores de esquema). |
| Activación | Opt-in: `--enable_spoon` con `--spoon_mode {off,enrich,verify}`; **`off` por defecto**. Sin el flag, la etapa 1 se comporta byte a byte como hoy. |
| Contrato de salida | El JSON de minería `{repo_id}_{mtc_id}.json` **no cambia de esquema**; toda la información de Spoon viaja en claves namespaced (`spoon_context`, `spoon_status`). |
| Fallo de Spoon | Nunca aborta el minado: `SpoonResult.status ∈ {ok, disabled, unavailable, timeout, error}` y el repositorio se procesa con tree-sitter igual que hoy. |

**Por qué auxiliar y no sustituto en la Tarea 1:** `ClassParser` define el contrato textual que consumen [`build_corpus.py`](build_corpus.py) (`body`, `class_signature`, `full_signature_parameters`, `fields[].original_string`) y los tres literales L1/L2/L3 del corpus. Sustituirlo es una migración mayor (Tarea 2). En la Tarea 1 Spoon aporta lo que tree-sitter no puede dar: **resolución de tipos y de invocaciones**, **jerarquía real del proyecto** y **clases anidadas declaradas**.

---

## 1) Encaje en la etapa 1 (sin romper nada)

```mermaid
flowchart TD
    A[analyze_project: clone_repo repo_path] --> B{enable_spoon}
    B -->|off| TS[ClassParser tree-sitter actual]
    B -->|on| SP[spoon_analyzer.analyze_repo_safely]
    SP -->|cache hit| OK[SpoonResult ok]
    SP -->|cache miss| JV[java -jar spoon-analyzer.jar]
    JV --> JS[spoon_analysis.json]
    JS --> OK
    SP -->|timeout or error| SK[SpoonResult timeout error]
    SK --> TS
    OK --> AD[spoon_adapters: indice por archivo y por tipo]
    AD --> TS2[ClassParser tree-sitter sin cambios]
    TS --> M[parse_test_cases + parse_potential_focal_methods]
    TS2 --> M
    M --> MATCH[match_test_cases]
    MATCH --> EXP[export_mtc JSON schema identico]
```

Punto de inserción exacto:

* [`analyze_project()`](find_map_tests_cases_from_repo.py:99) — tras `clone_repo` y antes de `find_map_test_cases(...)` ([`find_map_tests_cases_from_repo.py:148`](find_map_tests_cases_from_repo.py:148)): se resuelve el `SpoonResult` una sola vez por repositorio y se pasa como argumento **keyword-only**.
* [`find_map_test_cases()`](find_map_tests_cases_from_repo.py:192) — nueva firma `(root, language, output, repo, error_cloning, *, spoon=None)`. Los tests existentes la invocan posicionalmente ([`tests/integration/test_find_map_test_cases.py:135`](tests/integration/test_find_map_test_cases.py:135)), por lo que siguen compilando sin cambios.
* [`parse_potential_focal_methods()`](find_map_tests_cases_from_repo.py:552) — parámetro opcional `spoon_index=None`; si existe, adjunta `method['spoon_context']`.
* [`match_test_cases()`](find_map_tests_cases_from_repo.py:581) — parámetro opcional `spoon_context=None`; **no** cambia ninguna de las dos heurísticas actuales salvo que se active `--spoon_resolve_overloads` (off por defecto, ver §5.4).

Nada de lo anterior modifica `ClassParser.py`, `DependencyClassParser.py`, `dependency_parser_utils.py` ni `ParserUtils.py`.

---

## 2) Arquitectura del módulo Java

### 2.1 Layout (nuevo)

```text
java/spoon-analyzer/                       # proyecto Maven independiente (no toca el root Python)
├── pom.xml
├── build.ps1                              # mvn -q -DskipTests package + copia a tools/spoon/
├── build.sh
├── README.md
└── src/main/java/com/eljavatar/dynamtests/spoon/
    ├── SpoonAnalyzerMain.java             # CLI, orquestación, código de salida
    ├── cli/CliOptions.java                # parseo de flags sin dependencias externas
    ├── cli/ExitCodes.java
    ├── env/JavaRuntimeCheck.java          # valida JDK >= 17 y reporta versión/vendor
    ├── env/EncodingPolicy.java            # UTF-8 → ISO-8859-1 por archivo
    ├── scan/RepoScanner.java              # walk + include/exclude + límites
    ├── compliance/ComplianceLevelDetector.java
    ├── compliance/AnalysisAttemptPlanner.java
    ├── model/SpoonModelBuilder.java       # Launcher no-classpath + ignoreSyntaxErrors
    ├── model/ChunkedModelRunner.java      # opcional, repos > chunk-size archivos
    ├── collect/TypeCollector.java         # tipos por archivo, anidados, orden
    ├── collect/InheritanceIndexer.java    # (a) superclase, interfaces, subtipos del proyecto
    ├── collect/SignatureBuilder.java      # (c) firmas de métodos y constructores
    ├── collect/InvocationResolver.java    # (c) invocaciones + confianza + no resueltas
    ├── collect/SourceFragmentExtractor.java # body y firmas textuales desde SourcePosition
    ├── collect/DiagnosticCollector.java
    ├── model/…                            # DTOs inmutables (FileEntry, TypeEntry, MethodEntry,
    │                                      #   InvocationEntry, TypeRef, DiagnosticEntry, Stats, EnvironmentInfo)
    └── json/AnalysisJsonWriter.java       # Jackson, orden de campos fijo, escritura atómica
```

Artefacto distribuido: `tools/spoon/spoon-analyzer-1.0.0-shaded.jar` (+ `.sha256`), versionado con Git LFS.

### 2.2 CLI del JAR

```text
java -jar tools/spoon/spoon-analyzer-1.0.0-shaded.jar \
  --project <repo_root> \
  --output  <abs path>/spoon_analysis.json \
  [--compliance auto|max|<int>]          # default: auto
  [--compliance-cascade true|false]      # default: true
  [--encoding auto|UTF-8|<charset>]      # default: auto (UTF-8 con fallback por archivo)
  [--include <glob>]...                  # default: **/*.java
  [--exclude <glob>]...                  # default: **/src/test/**, **/target/**, **/build/**, **/.git/**
  [--max-files <int>]                    # default: 30000
  [--max-file-size-mb <int>]             # default: 4
  [--chunk-size <int>]                   # default: 0 (sin chunking)
  [--source-classpath <path>]...         # default: vacío (no-classpath puro)
  [--pretty true|false]                  # default: false
```

Códigos de salida (contrato con Python): `0` modelo construido (posiblemente parcial), `2` uso incorrecto, `3` JDK menor de 17, `4` `--project` inexistente, `5` sin archivos Java, `6` todas las estrategias fallaron, `7` error de E/S al escribir el JSON, `8` violación de invariantes internas.

### 2.3 Esqueleto comentado del flujo principal

Cada línea del orquestador queda documentada; es el contrato que se implementará en modo Code.

```java
public final class SpoonAnalyzerMain {

    public static void main(String[] args) {
        // 1) Delega en run(); System.exit propaga el código de salida al wrapper Python.
        System.exit(new SpoonAnalyzerMain().run(args));
    }

    int run(String[] args) {
        // 2) Parsea los flags a un objeto inmutable; cualquier flag desconocido => exit 2.
        CliOptions opts = CliOptions.parse(args);
        // 3) Acumula estadísticas, diagnósticos e intentos; se serializa al final.
        AnalysisReport report = new AnalysisReport(opts);
        try {
            // 4) Falla temprano si el runtime no es >= 17 (Spoon 11.x está compilado a bytecode 17).
            JavaRuntimeCheck.requireMin(17, report);
            // 5) Valida que --project exista y sea directorio; si no, exit 4.
            Path root = RepoScanner.requireProjectRoot(opts.project());
            // 6) Enumera archivos .java aplicando include/exclude y límites de tamaño/cantidad.
            List<Path> sources = new RepoScanner(opts).scan(root);
            // 7) Si no hay fuentes, exit 5 (repositorio sin Java: no es un error del pipeline).
            if (sources.isEmpty()) return report.fail(ExitCodes.NO_JAVA_FILES);
            // 8) Detecta el nivel de lenguaje del repo; guarda origen de la evidencia.
            ComplianceDecision decision = ComplianceLevelDetector.detect(root, opts);
            // 9) Construye la lista de niveles a intentar: detectado -> maximo -> tolerante.
            List<AnalysisAttempt> attempts = AnalysisAttemptPlanner.plan(decision, opts);
            // 10) Ejecuta los intentos en orden; se detiene en el primero que produzca modelo.
            CtModel model = null;
            for (AnalysisAttempt attempt : attempts) {
                model = new SpoonModelBuilder(opts).tryBuild(sources, attempt, report);
                if (model != null) { report.recordSuccess(attempt); break; }
            }
            // 11) Si ningún intento produjo modelo, exit 6 (el repositorio entero es inanalizable).
            if (model == null) return report.fail(ExitCodes.MODEL_BUILD_FAILED);
            // 12) Indexa tipos por archivo incluyendo anidados y orden de declaración.
            TypeIndex types = new TypeCollector(opts, report).collect(root, model);
            // 13) Construye el índice de herencia global del proyecto (subtitpos por supertipo).
            InheritanceIndexer.link(types);
            // 14) Completa firmas, cuerpos textuales e invocaciones por cada método.
            new SignatureBuilder(opts, report).fill(types);
            new SourceFragmentExtractor(root, opts).attachBodies(types);
            new InvocationResolver(opts, report, types).resolveAll();
            // 15) Serializa con orden de campos fijo y escribe de forma atómica (tmp + move).
            new AnalysisJsonWriter(opts).write(report.document(types));
            // 16) Salida 0: el modelo puede ser parcial; lo parcial se refleja en stats y diagnostics.
            return ExitCodes.OK;
        } catch (UsageException e) {
            // 17) Errores de uso -> 2, con mensaje en stderr (el wrapper lo propaga al log).
            return report.fail(ExitCodes.USAGE, e);
        } catch (Throwable t) {
            // 18) Cualquier fallo inesperado -> 8; nunca deja un JSON a medio escribir.
            return report.fail(ExitCodes.INTERNAL, t);
        } finally {
            // 19) Cierra el writer del JSON temporal si quedó abierto y libera recursos.
            report.closeQuietly();
        }
    }
}
```

### 2.4 Construcción del modelo (núcleo `no-classpath`)

```java
CtModel tryBuild(List<Path> sources, AnalysisAttempt attempt, AnalysisReport report) {
    // 1) Launcher es la fachada pública de Spoon; no usa Maven ni resuelve dependencias.
    Launcher launcher = new Launcher();
    Environment env = launcher.getEnvironment();
    // 2) Modo tolerante: las referencias a tipos ausentes quedan como referencias no ligadas
    //    en lugar de abortar; es la razón de ser del analizador auxiliar.
    env.setNoClasspath(true);
    // 3) Nivel de lenguaje del codigo analizado; independiente del JDK que ejecuta el JAR.
    env.setComplianceLevel(attempt.complianceLevel());
    // 4) Si el intento es tolerante, Spoon descarta los archivos con violaciones JLS
    //    en vez de fallar el batch completo (repos corruptos o con sintaxis exotica).
    env.setIgnoreSyntaxErrors(attempt.ignoreSyntaxErrors());
    // 5) Encoding explicito: evita el default de plataforma y permite fallback por archivo.
    env.setEncoding(attempt.charset());
    // 6) No necesitamos comentarios ni reimpresion: menos memoria y salida determinista.
    env.setCommentEnabled(false);
    env.setAutoImports(false);
    // 7) Silencia el logger de Spoon; los diagnósticos se recogen por nuestra cuenta.
    env.setLevel("OFF");
    // 8) Desactiva preview features: mismo input => mismo modelo.
    env.setPreviewFeaturesEnabled(false);
    // 9) Solo si el usuario paso --source-classpath (Tarea 2 / D4J con dependencias locales).
    if (!opts.sourceClasspath().isEmpty()) env.setSourceClasspath(opts.sourceClasspath());
    // 10) Se agregan los archivos uno por uno para controlar encoding y tamano.
    for (Path source : sources) launcher.addInputResource(source.toString());
    try {
        // 11) Construye el AST completo en memoria; puede lanzar SpoonException/SpoonModelBuildException.
        launcher.buildModel();
        return launcher.getModel();
    } catch (Exception e) {
        // 12) Se registra el intento fallido (nivel, causa, duracion) y se devuelve null
        //     para que el planner pase al siguiente nivel de la cascada.
        report.recordFailure(attempt, e);
        return null;
    }
}
```

### 2.5 Selección de `complianceLevel` (respuesta a la duda de versiones)

Dos dimensiones **independientes** que el analizador maneja por separado:

| Dimensión | Qué controla | Cómo se fija | Evidencia en el JSON |
|---|---|---|---|
| JDK de ejecución | Puede Spoon arrancar | `JAVA_HOME` / `java` del PATH; mínimo 17 | `environment.runtime_java_version` |
| `complianceLevel` | Qué sintaxis se puede parsear | `--compliance auto`, detectado o máximo | `environment.compliance_level_effective`, `compliance_level_source` |

**Por qué el JDK 17 no limita el código analizado.** El requisito de JDK 17 es de *bytecode del propio Spoon*. El parser JDT que Spoon embebe sí entiende sintaxis más nuevas: con Spoon 11.5.0 el `complianceLevel` admitido llega a 25. Por eso el JAR se compila con `release=17` y se ejecuta igual en JDK 17, 21 o 25.

**Estrategia de cascada (tres intentos máximo por repositorio):**

| Intento | `complianceLevel` | `ignoreSyntaxErrors` | Cuándo se usa |
|---|---|---|---|
| A | el detectado en el repo (o `max` si no hay evidencia) | `false` | Camino feliz: máxima fidelidad semántica y sin descartes silenciosos |
| B | máximo soportado por el runtime (sonda sobre 25 → 21 → 17 → 11 → 8) | `false` | A falló por violaciones JLS: el repo usa sintaxis más nueva que la detectada |
| C | máximo soportado | `true` | A y B fallaron: se salva todo lo parseable y se documentan los archivos descartados |

Reglas de diseño que sostienen la cascada:

1. **Subir el nivel nunca rompe sintaxis vieja**: un parser con `complianceLevel=25` acepta fuentes Java 7/8/11. El único fallo posible es «nivel demasiado bajo», por eso la cascada solo va hacia arriba.
2. **Empezar por el nivel detectado** evita diferencias semánticas sutiles (por ejemplo, el estatus de `assert`, el manejo de `var`, o el `@interface` como anotación) cuando el repo declara su nivel en `pom.xml`.
3. **`setIgnoreSyntaxErrors(true)` es la red de seguridad** para repos con archivos corruptos: descarta esos archivos, entrega el resto del modelo y deja constancia en `stats.files_dropped` y en `diagnostics[]`.
4. **Detección sin adivinar**: se leen, en este orden y con la primera evidencia disponible, `pom.xml` (`maven.compiler.release|source|target`, `java.version`, propiedades del `<parent>`), `build.gradle`/`build.gradle.kts` (`sourceCompatibility`, `targetCompatibility`, `languageVersion`), `.settings/org.eclipse.jdt.core.prefs` (`compliance`, `source`, `codegen.targetPlatform`) y `.classpath` (`org.eclipse.jdt.launching.JRE_CONTAINER` con `execEnv`). El origen exacto se escribe en `compliance_level_source` (por ejemplo `pom.xml:maven.compiler.release`).
5. **Los mineros no fijan versiones a mano**: `--compliance auto` es el default del wrapper Python; `--spoon-compliance 11` queda como escape hatch para experimentos reproducibles.

**Consecuencia práctica sobre Defects4J y repos históricos** (Java 7/8 en su mayoría): el intento A detecta 1.8 o 1.7 en `pom.xml`, el modelo se construye con `noClasspath`, y la cascada no se activa. Para repos sin build file (por ejemplo, corpora exportados) el default es `max`, que es el más permisivo.

### 2.6 Qué calcula cada collector (cobertura del punto 2 del encargo)

**(a) Herencia**

* `TypeCollector` produce por tipo: `superclass` y `interfaces` como `TypeRef` (`qualified_name`, `simple_name`, `resolved`), construidos con `CtTypeReference#getQualifiedName()` y `#getDeclaration() != null` para saber si el supertipo vive en el proyecto.
* `InheritanceIndexer` recorre **todos** los tipos del modelo una vez y construye `subtypes_by_supertype`, además de escribir en cada tipo `subtypes_in_project` y `supertypes_in_project`. Cubre clases, interfaces y `enum` (un `enum` implementa interfaces; su superclase implícita es `java.lang.Enum` y se marca `implicit=true`).
* Los subtipos se ordenan por *qualified name* para que el JSON sea determinista.

**(b) Clases declaradas por archivo, incluidas las internas**

* `TypeCollector` enumera `CtCompilationUnit#getDeclaredTypes()` más `CtType#getNestedTypes()` de forma recursiva, y registra por tipo: `declaration_order`, `is_nested`, `is_inner` (`CtType#isShadow`/`getDeclaringType()!=null && !isStatic`), `enclosing_type`, `modifiers`, `source_start_line`, `source_end_line`.
* Se cubren `class`, `interface`, `enum`, `annotation` y `record` (Spoon expone `CtRecord`). Las clases anónimas y locales **no** se emiten como tipos declarados (no tienen nombre estable); sus invocaciones sí se contabilizan en el método contenedor, lo que se documenta explícitamente.
* `files[].top_level_types` resume los tipos de primer nivel; `files[].parse_status` distingue `OK`, `SYNTAX_ERROR_DROPPED` y `IO_ERROR`.

**(c) Firmas e invocaciones resueltas hasta donde permita el no-classpath**

* `SignatureBuilder` compone: `signature` (`doSomething(int)`), `full_signature` (`public String doSomething(int val)`), `full_signature_parameters` (`public String doSomething(int)`), `parameter_types`, `return_type`, `is_constructor`, `is_static`, `is_abstract`, `is_varargs`, `throws`.
* `SourceFragmentExtractor` rebanado por `SourcePosition` (línea/columna de inicio y fin) recupera del archivo original: `body` (declaración completa, igual que `ClassParser`), `fields[].original_string` y el **texto de los tipos tal como están escritos** (necesario para que `parameters_list` coincida con los literales de tree-sitter, por ejemplo `Map.Entry<String,@NullableString>`).
* `InvocationResolver` emite por método `invocations[]` con: `name`, `argument_types`, `target_type`, `declaring_type`, `resolved_signature`, `on_field`, `is_static`, `position` y `resolution ∈ {INTERNAL, PROJECT, EXTERNAL, UNRESOLVED}`. La resolución usa, en este orden: `CtExecutableReference#getDeclaringType()`, tipo de la expresión receptora, índice de imports/paquete del propio repo, y por último heurística textual. Cada invocación declara su nivel de confianza, de modo que el consumidor puede decidir si la usa.
* Un método con cuerpo sintácticamente válido pero con tipos externos ausentes no pierde sus invocaciones: pierde solo `target_type` (que queda `null` con `resolution=UNRESOLVED`).

---

## 3) Contrato JSON (schema `1.0.0`)

Estructura estable, ordenada y sin rutas absolutas fuera de `repo.root`:

```json
{
  "schema_version": "1.0.0",
  "generator": {"name": "spoon-analyzer", "version": "1.0.0", "spoon_version": "11.5.0"},
  "environment": {
    "runtime_java_version": 17,
    "runtime_java_vendor": "Eclipse Adoptium",
    "compliance_level_requested": "auto",
    "compliance_level_effective": 11,
    "compliance_level_source": "pom.xml:maven.compiler.release",
    "compliance_candidates": [11, 25],
    "no_classpath": true,
    "ignore_syntax_errors": false,
    "encoding": "UTF-8",
    "attempts": [
      {"index": 1, "compliance_level": 11, "ignore_syntax_errors": false,
       "outcome": "MODEL_BUILT", "files_in_model": 9, "files_dropped": 1, "duration_ms": 812}
    ]
  },
  "repo": {"root": ".", "project_name": "sample_java_repo", "files_scanned": 10},
  "stats": {"files_parsed": 9, "files_dropped": 1, "types": 11, "methods": 47, "constructors": 6,
            "invocations_total": 130, "invocations_resolved": 118, "invocations_unresolved": 12,
            "types_unresolved": 7},
  "diagnostics": [
    {"severity": "ERROR", "kind": "SYNTAX_ERROR", "file": "src/main/com/eljavatar/broken/BrokenClass.java",
     "line": 3, "message": "Syntax error on token"}
  ],
  "files": [
    {
      "path": "src/main/com/eljavatar/focals/FocalContext.java",
      "package": "com.eljavatar.focals",
      "parse_status": "OK",
      "declared_type_count": 3,
      "top_level_types": ["com.eljavatar.focals.FocalContext"],
      "types": [
        {
          "qualified_name": "com.eljavatar.focals.FocalContext",
          "simple_name": "FocalContext",
          "kind": "CLASS",
          "declaration_order": 0,
          "is_nested": false,
          "is_inner": false,
          "enclosing_type": null,
          "modifiers": ["public"],
          "type_parameters": [],
          "superclass": {"qualified_name": "com.eljavatar.focals.Parent", "simple_name": "Parent",
                         "resolved": false, "implicit": false},
          "interfaces": [
            {"qualified_name": "com.eljavatar.focals.IAction", "simple_name": "IAction", "resolved": false},
            {"qualified_name": "java.lang.Cloneable", "simple_name": "Cloneable", "resolved": true}
          ],
          "signature": "public class FocalContext extends Parent implements IAction, Clonable",
          "source_start_line": 14,
          "source_end_line": 120,
          "subtypes_in_project": [],
          "supertypes_in_project": [],
          "fields": [
            {"name": "ext01", "type": "ExternalContext01", "type_resolved": false,
             "modifiers": ["private"], "is_static": false, "original_string": "private ExternalContext01 ext01;"}
          ],
          "constructors": [
            {"name": "FocalContext", "kind": "CONSTRUCTOR", "is_constructor": true,
             "parameter_types": [], "signature": "FocalContext()",
             "full_signature_parameters": "public FocalContext()",
             "body_present": true, "body_start_line": 20, "body_end_line": 22}
          ],
          "methods": [
            {"name": "doSomething", "kind": "METHOD", "is_constructor": false,
             "modifiers": ["public"], "is_static": false, "is_abstract": false, "is_varargs": false,
             "return_type": {"qualified_name": "java.lang.String", "simple_name": "String", "resolved": true},
             "parameters": [{"name": "val", "type": "int", "type_source": "SOURCE", "is_varargs": false}],
             "parameter_types": ["int"],
             "signature": "doSomething(int)",
             "full_signature": "public String doSomething(int val)",
             "full_signature_parameters": "public String doSomething(int)",
             "body_present": true, "body_start_line": 30, "body_end_line": 34,
             "body_sha1": "3f1c…",
             "invocations": [
               {"name": "helper", "argument_types": ["int"],
                "target_type": {"qualified_name": "com.eljavatar.focals.FocalContext", "simple_name": "FocalContext",
                                "resolved": true},
                "declaring_type": "com.eljavatar.focals.FocalContext",
                "resolved_signature": "helper(int)", "is_static": false, "on_field": null,
                "resolution": "INTERNAL", "confidence": "EXACT", "position": {"line": 31, "column": 26}}
             ],
             "field_accesses": [{"name": "counter", "target": "this", "type": "int", "resolved": true}],
             "method_references": [{"name": "methodReference", "target_type": "ExternalContext01", "resolved": false}],
             "instantiated_types": [{"qualified_name": "ExternalContext01", "resolved": false}],
             "local_variables": [{"name": "tmp", "type": "long", "resolved": true}]
            }
          ]
        }
      ]
    }
  ],
  "index": {
    "types_by_qualified_name": {"com.eljavatar.focals.FocalContext": {"file": "src/main/com/eljavatar/focals/FocalContext.java", "type_order": 0}},
    "subtypes_by_supertype": {"com.eljavatar.focals.Base": ["com.eljavatar.focals.Derived"]}
  }
}
```

Invariantes verificadas por pruebas:

1. `schema_version` semver; un consumidor Python rechaza mayor distinto de `1.x`.
2. `files[]` ordenado por `path`; `types[]` por `declaration_order`; `methods[]`/`constructors[]` por `source_start_line`; claves en orden de la tabla de DTOs (Jackson con `ORDER_MAP_ENTRIES_BY_KEYS` desactivado y `LinkedHashMap`).
3. Ninguna ruta absoluta del sistema fuera de `repo.root`; todas las rutas de archivo son relativas al repositorio con `/`.
4. `stats.invocations_total == stats.invocations_resolved + stats.invocations_unresolved`.
5. `sum(files[].declared_type_count) == stats.types`.
6. Un archivo con `parse_status != "OK"` tiene al menos un `diagnostics[]` con su `path`.

---

## 4) Cliente Python

### 4.1 [`spoon_analyzer.py`](spoon_analyzer.py) — API pública

```python
DEFAULT_TIMEOUT_S = 1800
EXIT_CODE_SEMANTICS = {0: "ok", 2: "usage", 3: "jdk_too_old", 4: "bad_project",
                       5: "no_java_files", 6: "model_build_failed", 7: "io_error", 8: "internal"}

@dataclass(frozen=True)
class SpoonConfig:
    enabled: bool = False
    mode: str = "enrich"                 # enrich | verify
    jar_path: Optional[str] = None       # --spoon_jar
    java_bin: Optional[str] = None       # --spoon_java / JAVA_HOME/bin/java
    timeout_s: int = DEFAULT_TIMEOUT_S
    compliance: str = "auto"             # auto | max | entero
    cache_dir: Optional[str] = None
    jvm_args: Tuple[str, ...] = ("-Xmx2g", "-Dfile.encoding=UTF-8")

def resolve_jar(config) -> Optional[Path]        # flag -> env -> <repo>/tools/spoon/*.jar (mas reciente)
def java_executable(config) -> str               # --spoon_java -> $JAVA_HOME/bin/java -> "java"
def is_available(config) -> bool                 # jar existe + `java -version` rc==0 ; lru_cache por (jar, java)
def compute_repo_fingerprint(repo_root, *, use_git=True) -> str
def analyze_repo_safely(repo_root, repo_id, cache_dir, config) -> SpoonResult   # NUNCA lanza
def run_spoon(repo_root, output_json, config) -> Path                            # puede lanzar; uso interno
```

`SpoonResult` es un `dataclass` con `status`, `data`, `diagnostics`, `duration_ms`, `fingerprint`, `cached`, `error_detail`, `exit_code`. `status` toma exactamente los valores `ok`, `disabled`, `unavailable`, `timeout`, `error`, `schema_mismatch`.

### 4.2 Caché por repositorio

* **Clave**: `<repo_id>/<fingerprint>/spoon_analysis.json`. Añadir `repo_id` evita colisiones cuando dos IDs distintos comparten contenido.
* **Fingerprint** (`compute_repo_fingerprint`): si el clon tiene `.git`, `git rev-parse HEAD` (`strategy="git_head"`, barato y exacto porque el clon es `depth=1`); si no (por ejemplo clases exportadas de Defects4J), `sha256` sobre líneas ordenadas `relpath\u0000sha1(content)` de los `**/*.java` que pasan los filtros (`strategy="content_hash"`); si el repositorio supera 20 000 archivos, `(count, total_bytes, max_mtime)` (`strategy="metadata_hash"`, documentado como aproximado).
* **Metadatos** en `meta.json` junto al JSON: `fingerprint`, `strategy`, `schema_version`, `generator.version`, `spoon_version`, `compliance_level_effective`, `status`, `exit_code`, `duration_ms`, `written_at_utc`.
* **Validación de hit**: JSON parseable, `schema_version` compatible (`1.x`), `fingerprint` del `meta.json` igual. Cualquier anomalía ⇒ *miss* y re-ejecución (nunca se propaga un JSON corrupto).
* **Escritura atómica**: el JAR escribe en `spoon_analysis.json.tmp-<pid>` y el wrapper hace `os.replace`; `meta.json` se escribe después. Si el proceso muere, no queda un hit inválido.
* **Desactivación**: `--spoon_cache_dir none` fuerza recálculo; `--spoon_cache_dir <ruta>` cambia la raíz; sin flag, `$DYNAMTESTS_SPOON_CACHE` o `<tmp>/spoon_cache`.
* **Concurrencia**: la etapa 1 usa `Pool` ([`find_map_tests_cases_from_repo.py:781`](find_map_tests_cases_from_repo.py:781)); el wrapper crea un directorio temporal único por proceso (`tempfile.mkdtemp`) y serializa la escritura del hit, así dos workers nunca comparten `*.tmp`.

### 4.3 Timeouts y errores (el minado nunca se rompe)

| Evento | Detección | Respuesta |
|---|---|---|
| JAR o `java` ausentes | `is_available` | `status="unavailable"`, se registra una vez por ejecución (`WARNING` único), pipeline sigue |
| `TimeoutExpired` | `Popen.communicate(timeout)` | `taskkill /F /T /PID` (Windows) o `killpg` (POSIX); `status="timeout"`; **no** se escribe hit de caché |
| Exit code ≠ 0 | `rc` en `EXIT_CODE_SEMANTICS` | `status="error"`, `error_detail` con las últimas 40 líneas de `stderr` y el `exit_code` |
| JSON ausente/ilegible | parseo | `status="error"`, `error_detail="invalid_json"`, nunca se cachea |
| `schema_version` incompatible | comparación semver | `status="schema_mismatch"`, se registra la versión encontrada |
| Éxito parcial (`files_dropped > 0`) | `stats` | `status="ok"` con `diagnostics`; se escribe `spoon_status.txt` en `dataset_out` |

Configuración del subproceso: lista de argumentos (nunca `shell=True`), `stdout`/`stderr` capturados en `text=True, encoding="utf-8", errors="replace"`, `cwd=repo_root`, `creationflags=CREATE_NO_WINDOW` en Windows, `env` saneado (sin `CLASSPATH` heredado, `JAVA_TOOL_OPTIONS` neutralizado para no contaminar el arranque del JVM).

### 4.4 [`spoon_adapters.py`](spoon_adapters.py) — adaptadores sin romper el formato

| Función | Contrato |
|---|---|
`build_type_index(document)` | `dict[(rel_path, qualified_name)] -> type_entry` y `dict[rel_path] -> file_entry`, más `index_by_simple_name` con detección de colisiones entre paquetes |
`to_class_parser_metadata(type_entry)` | Devuelve el **mismo conjunto de claves** que [`ClassParser.parse_file()`](ClassParser.py:32) para una clase: `class_name`, `superclass`, `interfaces`, `class_signature`, `class_modifier`, `has_constructor`, `fields`, `methods`, `imports`, `package`. Se compara por igualdad de *keyset* en `U-SPA-01`. |
`spoon_context_for_method(method_entry, invocation_entry)` | Bloque namespaced: `resolved_signature`, `declaring_type`, `resolution`, `confidence`, `argument_types`, `spoon_invocations[]` |
`merge_focal_context(ts_method, spoon_block)` | Copia defensiva; **añade** `spoon_context` y **nunca** reemplaza ni elimina claves existentes (`U-SPA-07`) |
`group_dependencies_by_class(method_entry)` | `{declaring_type: {resolved_signature: {...}}}` con la forma de `method_dependencies_by_class`, útil para la estrategia 2 |
`resolve_overload(focal_methods, invoked_signature)` | Resolución por aridad + tipo (exacto, luego *wrapper* con `JAVA_LANG_TYPES_MAPPER`, luego `unknownType`); devuelve `None` si hay ambigüedad |

Garantías de compatibilidad, verificadas por pruebas:

1. Claves nuevas siempre bajo `spoon_*`; el conjunto de claves del JSON exportado **no cambia** (`I-SPN-06`).
2. `body`, `class_signature`, `full_signature_parameters`, `parameters_list` y `fields[].original_string` provienen del **texto fuente** rebanado, no de la reimpresión de Spoon, para no alterar los literales L1/L2/L3 de [`build_format_corpus()`](build_corpus.py:416).
3. `spoon_adapters` **no** importa `tree_sitter`; es lógica pura sobre dicts y por tanto testeable sin JDK.

### 4.5 Wiring y flags nuevos en [`find_map_tests_cases_from_repo.py`](find_map_tests_cases_from_repo.py)

Flags añadidos a [`parse_args()`](find_map_tests_cases_from_repo.py:798) (todos con default que reproduce el comportamiento actual):

```text
--enable_spoon                 (flag; default False)
--spoon_mode {enrich,verify}   (default enrich)
--spoon_jar <path>             (default None -> env -> tools/spoon/)
--spoon_java <path>            (default None -> JAVA_HOME -> java)
--spoon_timeout <s>            (default 1800)
--spoon_compliance auto|max|N  (default auto)
--spoon_cache_dir <path|none>  (default None -> env -> tmp/spoon_cache)
--spoon_resolve_overloads      (flag; default False -> la xfail U-MAP-07 sigue siendo xfail)
```

Comportamiento por modo:

* `off`: cero llamadas a Spoon, cero claves nuevas, línea base intacta.
* `enrich`: `analyze_repo_safely` → `method['spoon_context']` en cada método focal candidato, `spoon_status` en el log y en `dataset_out/spoon_status.txt`. Si Spoon falla, se degrada a `off` para ese repositorio.
* `verify`: además escribe `dataset_out/spoon_validation.json` con discrepancias tree-sitter vs Spoon (métodos, firmas, conteo de invocaciones). No toca el JSON de minería; sirve para el análisis empírico de la tesis.

---

## 5) Archivos nuevos y modificados

### 5.1 Nuevos

| Ruta | Propósito |
|---|---|
`java/spoon-analyzer/pom.xml` | Proyecto Maven: `spoon-core 11.5.0`, `jackson-databind`, `maven-shade-plugin`, `release=17`, `enforcer` de versión de Java |
`java/spoon-analyzer/build.ps1`, `build.sh` | Compilación reproducible y copia del shaded JAR + `.sha256` a `tools/spoon/` |
`java/spoon-analyzer/README.md` | Requisitos (JDK 17+), build, matriz de compatibilidad, códigos de salida |
`java/spoon-analyzer/src/main/java/com/eljavatar/dynamtests/spoon/SpoonAnalyzerMain.java` | Orquestador (§2.3) |
`…/cli/CliOptions.java`, `…/cli/ExitCodes.java` | Flags y códigos de salida |
`…/env/JavaRuntimeCheck.java`, `…/env/EncodingPolicy.java` | Validación de runtime y política de encoding |
`…/scan/RepoScanner.java` | Walk con include/exclude y límites |
`…/compliance/ComplianceLevelDetector.java` | Detección de nivel (§2.5) |
`…/compliance/AnalysisAttemptPlanner.java` | Cascada de intentos |
`…/model/SpoonModelBuilder.java` | Launcher no-classpath (§2.4) |
`…/model/ChunkedModelRunner.java` | Análisis por bloques para repos grandes + fusión de JSON |
`…/collect/TypeCollector.java` | (b) tipos declarados y anidados |
`…/collect/InheritanceIndexer.java` | (a) herencia y subtipos del proyecto |
`…/collect/SignatureBuilder.java` | (c) firmas de métodos y constructores |
`…/collect/InvocationResolver.java` | (c) invocaciones resueltas y no resueltas |
`…/collect/SourceFragmentExtractor.java` | Rebanado de `body` y de tipos desde `SourcePosition` |
`…/collect/DiagnosticCollector.java`, `…/json/AnalysisJsonWriter.java`, `…/model/*.java` | Diagnósticos, serialización determinista, DTOs |
`tools/spoon/spoon-analyzer-1.0.0-shaded.jar` (+ `.sha256`) | Artefacto versionado con Git LFS |
`tools/spoon/README.md` | Contrato de ubicación, variable `DYNAMTESTS_SPOON_JAR`, actualización del JAR |
`spoon_analyzer.py` | Cliente Python: resolución, fingerprint, caché, timeouts, taxonomía (§4.1–4.3) |
`spoon_adapters.py` | Adaptadores de esquema y resolución de sobrecargas (§4.4) |
`docs/_sections/05_spoon_layer.md` | Documentación de la capa Spoon (contrato JSON, flags, compatibilidad) |
`tests/unit/test_spoon_analyzer.py` | `U-SPN-*` (§6.2) |
`tests/unit/test_spoon_adapters.py` | `U-SPA-*` (§6.3) |
`tests/integration/test_spoon_analysis.py` | `I-SPN-*` (§6.4) |
`tests/helpers/spoon_helpers.py` | Helpers de comparación estructural e invocación del JAR |
`tests/fixtures/spoon/inheritance_project/…` | Repo mínimo `Base`/`Derived`/`Inner` para herencia y anidamiento |
`tests/fixtures/spoon/golden/sample_java_repo.json` | Golden JSON revisado del fixture existente (no byte-exacto: comparación estructural) |
`tests/fixtures/spoon/golden/README.md` | Cómo regenerar el golden y qué se considera cambio de contrato |
`plans/TAREA1_SPOON_PLAN_V2.md` | Este documento |

### 5.2 Modificados

| Ruta | Cambio |
|---|---|
[`find_map_tests_cases_from_repo.py`](find_map_tests_cases_from_repo.py) | Flags de §4.5; hook en [`analyze_project()`](find_map_tests_cases_from_repo.py:99); parámetros keyword-only en [`find_map_test_cases()`](find_map_tests_cases_from_repo.py:192), [`parse_potential_focal_methods()`](find_map_tests_cases_from_repo.py:552) y [`match_test_cases()`](find_map_tests_cases_from_repo.py:581); líneas de log `Spoon: status=…` |
[`tests/conftest.py`](tests/conftest.py) | Fixtures `spoon_jar`, `java_runtime`, `spoon_document_fixture`, `spoon_golden`, `spoon_disabled_config`; ninguna fixture existente se altera |
[`pytest.ini`](pytest.ini) | Marcador nuevo `requires_java` (los tests del JAR real se saltan sin toolchain) |
[`tests/e2e/test_mini_pipeline.py`](tests/e2e/test_mini_pipeline.py) | `E-04` (pipeline con Spoon) y `E-05` (pipeline sin Spoon byte-idéntico) |
[`tests/TEST_PLAN.md`](tests/TEST_PLAN.md) | Sección B.12 con los IDs nuevos y actualización del total |
[`tests/README.md`](tests/README.md) | Marcador `requires_java`, requisitos JDK/Maven, cómo correr solo el bloque Spoon, línea base actualizada |
[`PIPELINE_STEPS.md`](PIPELINE_STEPS.md) | Etapa 1.5 «análisis Spoon opcional» entre la etapa 1 y la 2 |
[`README.md`](README.md) | Requisitos opcionales (JDK 17, JAR), flags nuevos |
[`docs/_sections/01_ast_mapping.md`](docs/_sections/01_ast_mapping.md) | Referencia cruzada a la capa Spoon |
[`.gitignore`](.gitignore) | `java/spoon-analyzer/target/`, `*.tmp-*`, `.spoon_cache/` |
[`.gitattributes`](.gitattributes) | Regla LFS `tools/spoon/*.jar` |

No se modifican: [`ClassParser.py`](ClassParser.py), [`DependencyClassParser.py`](DependencyClassParser.py), [`dependency_parser_utils.py`](dependency_parser_utils.py), [`ParserUtils.py`](ParserUtils.py), [`build_corpus.py`](build_corpus.py), [`clean_duplicates_and_build_dataset.py`](clean_duplicates_and_build_dataset.py), [`convert_json_corpus_to_csv_input.py`](convert_json_corpus_to_csv_input.py).

---

## 6) Plan de pruebas (alineado con `tests/`)

Convenciones heredadas: un archivo por unidad, IDs como prefijo del nombre del test, `pytestmark` por módulo, hermetismo total (`tmp_path`, sin red, sin `.rooignore`), y `pytest.importorskip`/skip limpio cuando falta una dependencia.

### 6.1 Fixtures nuevas ([`tests/conftest.py`](tests/conftest.py))

| Fixture | Scope | Comportamiento |
|---|---|---|
`java_runtime` | session | `shutil.which("java")` + `java -version`; `pytest.skip("JDK 17+ required")` si ausente o < 17 |
`spoon_jar` | session | Busca `tools/spoon/spoon-analyzer-*-shaded.jar`; `pytest.skip` si no existe |
`spoon_document_fixture` | session | Ejecuta el JAR **una vez** sobre una copia de `sample_java_repo` en `tmp_path_factory` y devuelve el `dict` parseado |
`spoon_golden` | session | Carga `tests/fixtures/spoon/golden/sample_java_repo.json` |
`spoon_disabled_config` | function | `SpoonConfig(enabled=False)` para los tests de modo `off` |

Todas las fixtures que invocan el JAR se marcan implícitamente: el módulo de test declara `pytestmark = [pytest.mark.integration, pytest.mark.requires_java]`.

### 6.2 `tests/unit/test_spoon_analyzer.py` — `U-SPN-*` (sin JDK)

| ID | Objetivo | Entrada / acción | Aserción exacta | Tipo |
|---|---|---|---|---|
`U-SPN-01` | `resolve_jar` precedencia | flag, `DYNAMTESTS_SPOON_JAR`, `tools/spoon/` | flag > env > glob ordenado por versión; `None` si no hay ninguno | normal |
`U-SPN-02` | `is_available` sin JAR | `SpoonConfig(jar_path="missing")` + spy de `subprocess.run` | devuelve `False` y **no** invoca el subproceso | borde |
`U-SPN-03` | timeout | fake `Popen` cuya `communicate` lanza `TimeoutExpired` | `status == "timeout"`; se llamó al *killer*; no se escribió caché | borde |
`U-SPN-04` | exit code ≠ 0 | fake `run` → `CompletedProcess(rc=6, stderr="boom")` | `status == "error"`, `exit_code == 6`, `"boom" in error_detail`, sin excepción | borde |
`U-SPN-05` | JSON inválido | fichero con `{` truncado | `status == "error"`, `error_detail` menciona `invalid_json`, no se cachea | borde |
`schema_version` incompatible | documento con `schema_version="2.0.0"` | `status == "schema_mismatch"` | borde |
`U-SPN-06` | caché hit | dos llamadas consecutivas, segunda con spy | el subproceso se ejecuta **una** vez; `result.cached is True` la segunda | normal |
`U-SPN-07` | invalidación | se escribe un `.java` nuevo con el mismo `repo_id` | `fingerprint` cambia y se re-ejecuta | normal |
`U-SPN-08` | atomicidad | `os.replace` parcheado para lanzar | no queda `spoon_analysis.json` definitivo ni `*.tmp-*` huérfano; `status == "error"` | borde |
`U-SPN-09` | modo `disabled` | `SpoonConfig(enabled=False)` | `status == "disabled"`, cero accesos a disco y cero subprocesos | normal |
`U-SPN-10` | fingerprint por git | `tmp_path` con `.git/HEAD` simulado | `strategy == "git_head"` y valor estable entre llamadas | normal |
`U-SPN-11` | fingerprint por contenido | sin `.git`, dos archivos | `strategy == "content_hash"`; cambiar un byte del archivo cambia el hash | normal |
`U-SPN-12` | subproceso sin shell | spy sobre `subprocess.Popen` | `args` es `list`, sin `shell=True`, `cwd == repo_root`, `encoding == "utf-8"` | regresión |

### 6.3 `tests/unit/test_spoon_adapters.py` — `U-SPA-*` (sin JDK)

| ID | Objetivo | Entrada | Aserción exacta | Tipo |
|---|---|---|---|---|
`U-SPA-01` | paridad de *keyset* | `to_class_parser_metadata()` vs [`ClassParser.parse_file()`](ClassParser.py:32) sobre `FocalContext.java` | `set(spoon_meta) == set(ts_meta)` | normal |
`U-SPA-02` | normalización de herencia | type entry sin supertipo / con interfaces | `""`, `"extends Parent"`, `"implements IAction, Clonable"` (literales observados en `U-AST-02`) | normal |
`U-SPA-03` | `class_signature` | `FocalContext` | `== 'public class FocalContext extends Parent implements IAction, Clonable'` | normal |
`U-SPA-04` | `fields` | `FocalContext` | `[(var_name, type, modifier)] == [('ext01','ExternalContext01','private'), ('fromSamePackExt01','SamePackageExternal01','private')]` | normal |
`U-SPA-05` | formato de `parameters` | `doSomething` | `parameters` con formato `nombre(tipos)` y `parameters_list` con la lista de tipos escritos | normal |
`U-SPA-06` | `full_signature_parameters` | `doSomething` | `== 'public String doSomething(int val)'` (formato consumido por [`dependency_parser_utils.py:151`](dependency_parser_utils.py:151)) | normal |
`U-SPA-07` | merge aditivo | dict de tree-sitter + bloque Spoon | las claves originales conservan valor idéntico (`==` sobre sub-dict) y existe `spoon_context` | normal |
`U-SPA-08` | invocación no resuelta | invocation entry con `resolution="UNRESOLVED"` | `declaring_type is None`, no lanza, `confidence != "EXACT"` | borde |
`U-SPA-09` | agrupación por clase | method entry con 3 invocaciones de 2 tipos | `group_dependencies_by_class` produce las dos claves con sus firmas, sin duplicados | normal |
`U-SPA-10` | sobrecarga por aridad/tipo | `[_overload("String"), _overload("long")]`, `compute(long)` | devuelve el candidato `long` (espejo verde de `U-MAP-07`) | normal |
`U-SPA-11` | sobrecarga ambigua | dos candidatos `unknownType` | `resolve_overload(...) is None` | borde |
`U-SPA-12` | determinismo | mismo documento serializado dos veces | bytes idénticos; `json.dumps(sort_keys=False)` estable | regresión |
`U-SPA-13` | `body` desde fuente | `FocalContext.doSomething` (golden) | `body` empieza por `public String doSomething(` y termina en `}` (comparación con el `body` de tree-sitter, tolerancia documentada a espacios finales) | normal |

### 6.4 `tests/integration/test_spoon_analysis.py` — `I-SPN-*` (`requires_java`)

| ID | Objetivo | Entrada | Aserción exacta | Tipo |
|---|---|---|---|---|
`I-SPN-01` | ejecución real + esquema | `spoon_document_fixture` sobre `sample_java_repo` | `schema_version == "1.0.0"`; `len(files) == 9` (`src/main`, los 9 `.java`); `FocalContext` con 2 constructores y 7–8 métodos; invariant §3.4–3.6 | normal |
`I-SPN-02` | clases anidadas | `ExternalContext04.java` (clase interna en el mismo archivo) | el tipo anidado aparece con `is_nested == True` y `enclosing_type` correcto, `declared_type_count == 2` | normal |
`I-SPN-03` | herencia del proyecto | `inheritance_project` (`Base`, `Derived`, `Holder.Inner`) | `Derived.superclass.qualified_name == "…Base"` y `resolved is True`; `Base.subtypes_in_project == ["…Derived"]`; `index.subtypes_by_supertype` coherente | normal |
`I-SPN-04` | tolerancia no-classpath | copia con un archivo que importa `org.inexistente.Thing` | `parse_status == "OK"`, `stats.types_unresolved > 0`, `exit_code == 0` | borde |
`I-SPN-05` | archivo corrupto | copia con `BrokenClass.java` | ese archivo con `parse_status == "SYNTAX_ERROR_DROPPED"` y un diagnóstico; el resto analizado; `files_dropped == 1` | borde |
`I-SPN-06` | cascada de compliance | proyecto con un build file que declara `8` pero usa `var` y `record` | el primer intento falla y el JSON final tiene `attempts.length == 2`, `compliance_level_effective > 8`, `files_dropped == 0` | normal |
`I-SPN-07` | enrich no rompe esquema | `find_map_test_cases(..., spoon=result)` sobre `java_tmp_tree` | tupla `(1, 7, 1, 4, True, True, False)`; los 4 JSON exportados tienen exactamente las mismas claves que sin Spoon; `spoon_context` presente en `focal_method` | normal |
`I-SPN-08` | enrich no rompe el corpus | JSON de `I-SPN-07` → [`build_format_corpus()`](build_corpus.py:416) | el literal L2 sigue siendo idéntico al de `U-FMT-02` | regresión |
`I-SPN-09` | degradación por timeout | `subprocess.Popen` fake que lanza `TimeoutExpired` | tupla idéntica a la línea base; `log.txt` contiene `Spoon: status=timeout`; `dataset_out/spoon_status.txt` existe | regresión |
`I-SPN-10` | degradación por JAR ausente | `--spoon_jar` inexistente | tupla idéntica; `Spoon: status=unavailable` **una sola vez** por ejecución | regresión |
`I-SPN-11` | cliente + caché end-to-end | dos ejecuciones sobre el mismo `repo_id` | la segunda no lanza `java` (`cached=True`), duración casi nula, documento idéntico | normal |
`I-SPN-12` | `verify` no contamina | `--spoon_mode verify` | se escribe `spoon_validation.json`; los JSON de minería no contienen `spoon_context` y son idénticos a `off` | normal |

### 6.5 End-to-end

| ID | Objetivo | Aserción |
|---|---|---|
`E-04` | mini-pipeline con `--spoon_mode enrich` (skip sin JAR) | mismas rutas que `E-01`, CSV con cabecera de `U-CSV-01` y 2 filas; los 6 `raw/*.txt` con el mismo número de líneas (`E-03`) |
`E-05` | mini-pipeline con Spoon `off` | salida **byte-idéntica** a la ejecución actual (protege la línea base) |

### 6.6 Resultado esperado de la batería

| Antes | Después |
|---|---|
`73 passed, 5 xfailed` | `73 passed, 5 xfailed` + `12` `U-SPN` + `13` `U-SPA` que corren siempre + `12` `I-SPN` + `2` `E` que corren con JDK 17 + JAR y se saltan limpiamente sin ellos |

Criterios de aceptación (se añaden a `E.3` de [`tests/TEST_PLAN.md`](tests/TEST_PLAN.md:419)):

1. `pytest -m "not slow"` sigue con **0 failed, 0 errors** y exactamente 5 `xfailed`; `U-MAP-07` **sigue siendo xfail** (`--spoon_resolve_overloads` off).
2. Sin JDK ni JAR: los bloques `U-SPN`/`U-SPA` pasan y los `I-SPN`/`E-04` se reportan como `skipped`, nunca `error` de colección.
3. `schema_version` invariantes §3.1–3.6 verificadas por `I-SPN-01`.
4. Ningún test toca `corpus/`, `dataset/`, `repos/`, `mining_results/`, red ni rutas `E:/…` o `/root/…`; el JAR se ejecuta solo contra copias en `tmp_path`.
5. El JSON exportado por la etapa 1 mantiene exactamente su *keyset* con Spoon en `enrich` (`I-SPN-07`) y los literales L1/L2/L3 no cambian (`I-SPN-08`).

---

## 7) Riesgos y mitigaciones

| # | Riesgo | Impacto | Mitigación |
|---|---|---|---|
R1 | `complianceLevel` bajo en un repo moderno ⇒ modelo vacío | Pérdida de señal Spoon | Cascada A→B→C (§2.5) y `compliance_level_effective` visible en el JSON |
R2 | JDK local distinto de 17 en la máquina de minado | `UnsupportedClassVersionError` | `JavaRuntimeCheck` (exit 3) + mensaje accionable; `--spoon_java` para apuntar a otro JDK; smoke test `I-SPN-01` |
R3 | Repos grandes (> 10k archivos) agotan memoria | OOM del JVM | `-Xmx2g` configurable + `--max-files` + `ChunkedModelRunner` por bloques con fusión de JSON |
R4 | Encoding mixto en repos antiguos | Archivos descartados | `EncodingPolicy` con UTF-8 estricto y fallback ISO-8859-1 por archivo; se reporta en `diagnostics` |
R5 | Divergencia textual Spoon vs tree-sitter en `body`/firmas | Rompe L1/L2/L3 | `SourceFragmentExtractor` rebanado del fuente + `I-SPN-08` + `U-SPA-13` |
R6 | Spoon agrega 10–60 s por repositorio | Costo de minado | Caché por `fingerprint` (`U-SPN-06`) + timeout + ejecución opcional por repositorio |
R7 | JAR de ~40 MB en Git | Peso del repo | Git LFS + `.sha256` + `build.ps1` reproducible |
R8 | Falla de Spoon que aborta el lote | Pérdida de repositorios | `analyze_repo_safely` nunca lanza; `I-SPN-09`/`I-SPN-10` fijan la degradación |
R9 | `spoon_context` infla el JSON de minería | Tamaño del dataset | Modo `enrich` acotado a invocaciones del método focal; `verify` escribe archivo aparte; el corpus final no cambia |

---

## 8) Orden de implementación propuesto

1. Esqueleto Maven + `build.ps1` + `JavaRuntimeCheck` (compila y produce JAR vacío válido).
2. CLI, DTOs, `AnalysisJsonWriter` y códigos de salida (JSON mínimo verificable).
3. `RepoScanner` + `EncodingPolicy` + `ComplianceLevelDetector` + `AnalysisAttemptPlanner`.
4. `SpoonModelBuilder` no-classpath + `DiagnosticCollector` (modelo parcial tolerante).
5. `TypeCollector` + `InheritanceIndexer` (puntos (a) y (b) del encargo).
6. `SignatureBuilder` + `SourceFragmentExtractor` + `InvocationResolver` (punto (c)).
7. `ChunkedModelRunner` + empaquetado en `tools/spoon/` + LFS.
8. `spoon_analyzer.py` (resolución, fingerprint, caché atómica, timeouts) y sus `U-SPN-*`.
9. `spoon_adapters.py` y sus `U-SPA-*`.
10. Wiring en [`find_map_tests_cases_from_repo.py`](find_map_tests_cases_from_repo.py) + `I-SPN-07`…`I-SPN-12`.
11. Fixtures, golden y `E-04`/`E-05`.
12. Documentación (`docs/_sections/05_spoon_layer.md`, [`PIPELINE_STEPS.md`](PIPELINE_STEPS.md), [`README.md`](README.md), [`tests/TEST_PLAN.md`](tests/TEST_PLAN.md), [`tests/README.md`](tests/README.md)) y verificación de línea base.

---

## 9) Decisiones pendientes de tu aprobación

1. **JDK de referencia documentado**: ¿JDK 17 LTS como mínimo soportado (el JAR corre igual en 21/25) o fijamos 21 como recomendado en la documentación?
2. **`--compliance auto` con default `max`**: para repos sin build file, ¿prefieres arrancar directamente en el máximo soportado (más rápido, menos semántica fina) o detectar primero y usar `8` como fallback conservador?
3. **Modo `verify`**: ¿se incluye en la Tarea 1 (escribe `spoon_validation.json`) o se difiere a la Tarea 2 para reducir alcance?
4. **`ChunkedModelRunner`**: ¿entra en la Tarea 1 o queda como diseño con activación solo cuando `files > 5000`?
5. **Versionado del JAR**: ¿`1.0.0` fijo en `tools/spoon/spoon-analyzer-1.0.0-shaded.jar` o nombre sin versión (`spoon-analyzer.jar`) para simplificar la resolución del wrapper?
6. **`--spoon_resolve_overloads`**: se deja **off** por defecto para que `U-MAP-07` siga siendo `xfail`; activarlo en una tarea posterior implica borrar esa `xfail` según la política de [`tests/README.md`](tests/README.md:243). ¿Confirmas ese diferimiento?

---

## 10) Estado de implementación (aprobado y ejecutado)

Decisiones aplicadas: JDK 17 mínimo, `--compliance auto` con detección y fallback
al máximo, modo `verify` incluido, `ChunkedModelRunner` incluido, JAR
`tools/spoon/spoon-analyzer-1.0.0-shaded.jar`, `--spoon_resolve_overloads`
diferido.

Resultado de la batería sin JDK/Maven en la máquina:

```text
python -m pytest tests -q -p no:warnings
101 passed, 11 skipped, 5 xfailed
```

Los 11 `skipped` son exactamente el bloque `requires_java` (10 `I-SPN` + `E-04`).

### Desviaciones respecto del plan, con su motivo

| # | Plan original | Implementado | Motivo |
|---|---|---|---|
| D1 | `tests/fixtures/spoon/golden/sample_java_repo.json` versionado | Directorio + `README.md` + [`regenerate_golden.py`](tools/spoon/regenerate_golden.py:1); `I-SPN-01` compara con el golden **solo si existe** | El golden requiere ejecutar el JAR (Maven + JDK 17), que no están instalados en la máquina de trabajo. La comparación por conjuntos ya está implementada y se activa al generarlo |
| D2 | `U-SPA-13` compara el `body` de Spoon con el de tree-sitter | `U-SPA-13` verifica el contrato del contexto (tipo declarante, archivo, rango de líneas, SHA-1, `compare_types`) | La comparación textual requiere el documento real; queda cubierta por `I-SPN-01`/`I-SPN-08` cuando el JAR está presente |
| D3 | `--max-files` por defecto 30 000 | 40 000 (ajuste del usuario en [`CliOptions`](java/spoon-analyzer/src/main/java/com/eljavatar/dynamtests/spoon/cli/CliOptions.java:22)) | Repositorios objetivo de la tesis superan los 30 000 archivos |
| D4 | `E-04`/`E-05` dentro de `tests/e2e/test_mini_pipeline.py` | Módulo propio [`tests/e2e/test_spoon_pipeline.py`](tests/e2e/test_spoon_pipeline.py:1) | El módulo existente tiene 558 líneas y su `pipeline_run` está acoplado a E-01..E-03; un módulo hermano evita tocar esa línea base |
| D5 | `to_class_parser_metadata()` incluye `imports` | Sí, pero como lista vacía documentada | Spoon no emite imports; tree-sitter sigue siendo la autoridad y el adaptador es aditivo |
| D6 | Compilación Java verificada en CI local | **No verificada**: no hay JDK/Maven en la máquina. Se validó el código con el servidor de lenguaje del editor (0 errores en los 20 archivos nuevos) | Requiere ejecutar `java/spoon-analyzer/build.ps1` en una máquina con JDK 17 y Maven 3.9+ |

### Verificación pendiente (una sola vez, con toolchain)

```bash
powershell -ExecutionPolicy Bypass -File java\spoon-analyzer\build.ps1
python tools/spoon/regenerate_golden.py
python -m pytest -m requires_java -q
```

Si `mvn package` revela alguna diferencia de API de Spoon 11.5.0, los puntos de
contacto están aislados en `SpoonModelBuilder`, `TypeCollector`,
`SignatureBuilder` e `InvocationResolver`; el contrato JSON y sus pruebas no
dependen de la firma exacta de la API.
