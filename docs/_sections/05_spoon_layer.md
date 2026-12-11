# 05 — Capa auxiliar de análisis estático con Spoon (v2, Tarea 1)

Documento de referencia de la capa que complementa la etapa 1 con
[Spoon](https://spoon.gforge.inria.fr/). Responde a tres preguntas: **qué** se
analiza, **cómo** se integra sin romper el pipeline y **cuándo** se degrada.

Archivos cubiertos: [`spoon_analyzer.py`](spoon_analyzer.py), [`spoon_adapters.py`](spoon_adapters.py),
`java/spoon-analyzer/**` y [`tools/spoon/`](tools/spoon).

La capa es **opt-in**: sin `--enable_spoon`, la etapa 1 se comporta byte a byte
como antes de la v2 ([`find_map_tests_cases_from_repo.py`](find_map_tests_cases_from_repo.py:192)).

---

## 1) Por qué existe y qué aporta

| Necesidad | tree-sitter ([`ClassParser`](ClassParser.py:15)) | Spoon |
|---|---|---|
| Sintaxis y cuerpos textuales | Sí, fiel al fuente | Sí (posiciones + rebanado del fuente) |
| Tipos resueltos de variables y expresiones | No (inferencia textual) | Sí, hasta donde permita `noClasspath` |
| Invocaciones con tipo declarante | Heurística por imports/paquete | `CtInvocation#getExecutable()` + declarante |
| Jerarquía del proyecto (`subtypes`) | No | Sí, índice global |
| Clases anidadas declaradas | No (solo clases de primer nivel) | Sí (`getNestedTypes`) |
| Cuerpo y firma textuales | Sí, autoridad | Rebanado del fuente para no divergir |

En la Tarea 1 Spoon es **auxiliar**: no sustituye a `ClassParser`, porque el
corpus ([`build_format_corpus()`](build_corpus.py:416)) y sus literales L1/L2/L3
dependen del formato textual de tree-sitter.

---

## 2) Flujo completo

```mermaid
flowchart TD
    A[analyze_project: clon] --> B{enable_spoon}
    B -->|no| TS[ClassParser tree-sitter]
    B -->|si| SP[analyze_repo_safely]
    SP -->|cache hit| OK[SpoonResult ok]
    SP -->|cache miss| JV[java -jar spoon-analyzer.jar]
    JV --> JS[spoon_analysis.json]
    JS --> OK
    SP -->|timeout o error| DEG[degradacion]
    DEG --> TS
    OK --> AD[spoon_adapters]
    AD --> TS2[ClassParser sin cambios]
    TS --> M[parse y match]
    TS2 --> M
    M --> EX[export_mtc schema identico]
```

Puntos de inserción exactos:

* [`analyze_project()`](find_map_tests_cases_from_repo.py:99): resuelve el
  `SpoonResult` una vez por repositorio, antes de `find_map_test_cases`.
* [`find_map_test_cases()`](find_map_tests_cases_from_repo.py:192): parámetros
  keyword-only `spoon` y `spoon_resolve_overloads`.
* [`parse_potential_focal_methods()`](find_map_tests_cases_from_repo.py:552) y
  [`parse_test_cases()`](find_map_tests_cases_from_repo.py:512): añaden
  `method['spoon_context']` cuando el índice está disponible.
* [`match_test_cases()`](find_map_tests_cases_from_repo.py:581): la resolución de
  sobrecargas solo se activa con `--spoon_resolve_overloads`.

---

## 3) Compatibilidad de versiones (JDK vs `complianceLevel`)

Son dos dimensiones independientes:

| Dimensión | Qué controla | Valor en DynaMTests |
|---|---|---|
| JDK de ejecución | Que el JAR arranque | **JDK 17+** (Spoon 11.x está compilado a bytecode 17); funciona en 17, 21 y 25 |
| `complianceLevel` | Qué sintaxis se parsea | `--compliance auto` (detección) → cascada |

Matriz de referencia:

| Versión de Spoon | JDK mínimo de ejecución | `complianceLevel` soportado |
|---|---|---|
| 11.5.0 (pineada) | 17 | 1.4 … 25 (JDT 3.46; 21 garantizado) |
| 10.4.2 | 11 | hasta 17 |
| 9.x | 8 | hasta 15/16 |

Cascada de intentos (`environment.attempts[]` en el JSON):

| Intento | Nivel | `ignoreSyntaxErrors` | Cuándo |
|---|---|---|---|
| A | detectado en el repo (o máximo) | `false` | camino feliz: máxima fidelidad semántica |
| B | máximo preferido (21) | `false` | A falló por violaciones JLS |
| C | máximo | `true` | A y B fallaron: se salva lo parseable |

Detección (primera evidencia disponible, se toma el **máximo** de un repo
multimódulo):

* `pom.xml`: `maven.compiler.release|source|target`, `java.version`;
* `build.gradle[.kts]`: `sourceCompatibility`, `targetCompatibility`, `JavaLanguageVersion.of(...)`;
* `.settings/org.eclipse.jdt.core.prefs`: `compliance`, `source`, `codegen.targetPlatform`;
* `.classpath`: `JavaSE-N` / `execEnv/...`.

El origen se publica en `environment.compliance_level_source` y la evidencia en
`environment.compliance_level_evidence`. Repositorios históricos (Defects4J,
Java 7/8) aciertan en el intento A; el intento C solo aparece en repos con
archivos corruptos.

---

## 4) Contrato JSON (`schema_version` `1.0.0`)

Bloques de primer nivel: `schema_version`, `generator`, `environment`, `repo`,
`stats`, `diagnostics`, `files`, `index`.

Por cada archivo (`files[]`): `path` (relativa POSIX), `package`,
`parse_status` (`OK`, `NOT_IN_MODEL`, `SYNTAX_ERROR_DROPPED`, `IO_ERROR`),
`declared_type_count`, `top_level_types`, `types[]`.

Por cada tipo (`types[]`):

* **identidad**: `qualified_name`, `simple_name`, `kind` (`CLASS`, `INTERFACE`,
  `ENUM`, `ANNOTATION`, `RECORD`), `declaration_order`, `source_start_line`,
  `source_end_line`;
* **anidamiento**: `is_nested`, `is_inner` (anidada no estática), `enclosing_type`;
* **herencia**: `superclass` y `interfaces` como `TypeRef`
  (`qualified_name`, `simple_name`, `resolved`, `implicit`), más
  `subtypes_in_project` y `supertypes_in_project`;
* **miembros**: `fields[]` (con `original_string` textual), `constructors[]` y
  `methods[]`.

Por cada método/constructor: `signature`, `full_signature`,
`full_signature_parameters`, `parameter_types`, `return_type`, `modifiers`,
`annotations`, `is_constructor`, `is_static`, `is_abstract`, `is_varargs`,
`body_present`, `body_start_line`, `body_end_line`, `body_sha1`, y:

* `invocations[]`: `name`, `argument_types`, `target_type`, `declaring_type`,
  `resolved_signature`, `is_static`, `on_field`,
  `resolution` (`INTERNAL`, `PROJECT`, `EXTERNAL`, `UNRESOLVED`),
  `confidence` (`EXACT`, `INFERRED`, `UNKNOWN`), `line`, `column`;
* `field_accesses[]`, `method_references[]`, `instantiated_types[]`,
  `local_variables[]`.

`index` contiene `types_by_qualified_name` y `subtypes_by_supertype`.

Invariantes verificadas por `I-SPN-01`:

1. `schema_version` es `1.x`;
2. `files[]` ordenado por `path`, `types[]` por declaración;
3. `stats.invocations_total == resolved + unresolved`;
4. `sum(declared_type_count) == stats.types`;
5. todo archivo con `parse_status != OK` tiene al menos un diagnóstico propio.

---

## 5) Cliente Python y caché

[`spoon_analyzer.py`](spoon_analyzer.py):

* **Resolución del JAR**: `--spoon_jar` → `$DYNAMTESTS_SPOON_JAR` →
  `tools/spoon/spoon-analyzer-*-shaded.jar` (mayor versión).
* **Disponibilidad**: JAR + `java -version` ≥ 17; se cachea por `(jar, java)`.
* **Huella**: `git rev-parse HEAD` en clones (`git_head`), `sha256` de rutas y
  contenidos (`content_hash`), o `(count, bytes, mtime)` en repos con más de
  20 000 archivos (`metadata_hash`).
* **Caché**: `<cache>/<repo_id>/<fingerprint[:16]>/spoon_analysis.json` +
  `meta.json`; se valida esquema y huella en cada lectura y se publica con
  `os.replace`.
* **Timeouts**: `Popen.communicate(timeout)` + `taskkill /F /T` (Windows) o
  `killpg` (POSIX); nunca se cachea un timeout.
* **Estados**: `ok`, `disabled`, `unavailable`, `timeout`, `error`,
  `schema_mismatch`. `analyze_repo_safely()` **no lanza**.

`--spoon_cache_dir none` deshabilita la caché; sin flag se usa
`$DYNAMTESTS_SPOON_CACHE` o `<directorio del split>/_spoon_cache`.

---

## 6) Adaptadores y modos

[`spoon_adapters.py`](spoon_adapters.py):

| Función | Contrato |
|---|---|
`build_type_index()` | índice `path → file`, `qualified → type`, `simple → [qualified]`, `subtypes` |
`to_class_parser_metadata()` | mismo *keyset* que `ClassParser.parse_file()` (11 claves) |
`spoon_method_to_metadata()` | método con el *keyset* de `get_function_metadata()` |
`merge_focal_context()` | copia + `spoon_context`; **nunca** reemplaza claves |
`group_dependencies_by_class()` | invocaciones `PROJECT`/`EXTERNAL` por tipo declarante |
`resolve_overload()` | aridad + tipo (exacto, wrapper, `unknownType`); `None` si hay empate |
`compare_types()` | discrepancias tree-sitter vs Spoon (modo `verify`) |

Modos de `--spoon_mode`:

* `enrich` (default): `spoon_context` en el método focal y en el caso de prueba;
* `verify`: no toca el JSON de minería; escribe
  `dataset_out/spoon_validation.json` con las comparaciones.

---

## 7) Recetas operativas

```bash
# 1) Construir el JAR (una vez por versión de Spoon)
powershell -ExecutionPolicy Bypass -File java\spoon-analyzer\build.ps1

# 2) Minar con la capa activa (enriquecimiento)
python find_map_tests_cases_from_repo.py \
  --repos_file repos.json --tmp tmp/ --output mining/output/ \
  --output_empty mining/empty/ --enable_spoon --spoon_mode enrich

# 3) Analizar un repositorio suelto (sin clonar)
python spoon_analyzer.py path/al/repo --repo-id local --cache-dir _spoon_cache

# 4) Degradar explícitamente para reproducir la línea base
python find_map_tests_cases_from_repo.py --repos_file repos.json
```

Distribución del JAR: `tools/spoon/spoon-analyzer-1.0.0-shaded.jar` (+ `.sha256`)
versionado con Git LFS; ver [`tools/spoon/README.md`](tools/spoon/README.md).

---

## 8) Cobertura de pruebas

| Bloque | IDs | Requiere JDK |
|---|---|---|
| Cliente (resolución, caché, timeouts, contrato) | `U-SPN-01..12` | no |
| Adaptadores (paridad, merge, sobrecargas) | `U-SPA-01..13` | no |
| Integración (documento real, herencia, tolerancia, cascada, etapas) | `I-SPN-01..12` | sí |
| End-to-end | `E-04`, `E-05` | solo `E-04` |

Los tests con JDK se marcan `requires_java` y se saltan limpiamente cuando el JAR
o el JDK 17+ no están disponibles; la batería nunca falla por ausencia de
toolchain. Ver [`tests/TEST_PLAN.md`](tests/TEST_PLAN.md) §B.12.

---

## 9) Riesgos conocidos y límites

1. **Clases anónimas y locales** no se emiten como tipos (sin nombre estable); sus
   invocaciones cuentan en el ejecutable contenedor.
2. **Encoding mixto**: Spoon parsea con un único charset; el rebanado textual de
   Python/Java aplica fallback UTF-8 → ISO-8859-1 por archivo.
3. **`resolved=false` no es un error**: en `noClasspath` significa "tipo fuera del
   repositorio"; el consumidor decide si usa el dato.
4. **`--spoon_resolve_overloads`** está desactivado por defecto: activarlo
   convierte la `xfail` U-MAP-07 en verde y exige actualizar
   [`tests/TEST_PLAN.md`](tests/TEST_PLAN.md) y borrar ese `xfail` en el mismo
   commit.
