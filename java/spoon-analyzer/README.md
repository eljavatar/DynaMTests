# spoon-analyzer — módulo auxiliar de análisis estático (DynaMTests v2)

Analizador tolerante a fallos construido sobre [Spoon](https://spoon.gforge.inria.fr/) que
entrega, por repositorio Java, un JSON estructurado por archivo y por tipo con:

1. relaciones de herencia (`superclass`, `interfaces`, `subtypes_in_project`, `supertypes_in_project`);
2. todas las clases declaradas por archivo, incluidas las anidadas (`is_nested`, `is_inner`, `enclosing_type`);
3. firmas de métodos y constructores e invocaciones resueltas hasta donde permite el modo `no-classpath`.

Este módulo **no** sustituye a `ClassParser` en la Tarea 1: complementa la etapa 1 y su salida viaja en
claves namespaced (`spoon_context`). El contrato completo del JSON está en
[`docs/_sections/05_spoon_layer.md`](../../docs/_sections/05_spoon_layer.md) y el plan de la tarea en
[`plans/TAREA1_SPOON_PLAN_V2.md`](../../plans/TAREA1_SPOON_PLAN_V2.md).

## Requisitos

| Componente | Versión mínima | Motivo |
|---|---|---|
| JDK | 17 | Spoon 11.x está compilado a bytecode 17 (`UnsupportedClassVersionError` si es menor) |
| Maven | 3.9 | Compilación y shade |
| Spoon | 11.5.0 (pineado en `pom.xml`) | `complianceLevel` hasta 25 y `setIgnoreSyntaxErrors` |

El JAR compilado con `release=17` funciona igual sobre JDK 17, 21 y 25. El JDK que ejecuta el
analizador y el nivel de lenguaje del código analizado son dimensiones independientes: el nivel se
controla con `--compliance` y se resuelve por cascada (ver más abajo).

## Compilar y distribuir

```powershell
# Windows
powershell -ExecutionPolicy Bypass -File java\spoon-analyzer\build.ps1
```

```bash
# POSIX
bash java/spoon-analyzer/build.sh
```

Ambos scripts producen `tools/spoon/spoon-analyzer-1.0.0-shaded.jar` y su `.sha256`. El JAR se
versiona con Git LFS (ver `.gitattributes`).

## Uso

```text
java -jar tools/spoon/spoon-analyzer-1.0.0-shaded.jar \
  --project <repo_root> \
  --output  <ruta>/spoon_analysis.json \
  [--compliance auto|max|<int>]      # default: auto
  [--compliance-cascade true|false]  # default: true
  [--encoding auto|UTF-8|<charset>]  # default: auto (UTF-8 con fallback ISO-8859-1 por archivo)
  [--include <glob>]...              # default: **/*.java
  [--exclude <glob>]...              # default: **/src/test/**, **/target/**, **/build/**, **/.git/**
  [--max-files <int>]                # default: 30000
  [--max-file-size-mb <int>]         # default: 4
  [--chunk-size <int>]               # default: 0 (sin chunking)
  [--source-classpath <path>]...     # default: vacío (no-classpath puro)
  [--pretty true|false]              # default: false
```

### Cascada de `complianceLevel`

| Intento | Nivel | `ignoreSyntaxErrors` | Cuándo |
|---|---|---|---|
| A | detectado en el repo (`pom.xml`, `build.gradle`, JDT prefs, `.classpath`) o `max` | `false` | camino feliz |
| B | máximo soportado por el runtime (sonda 25 → 21 → 17 → 11 → 8) | `false` | A falló por violaciones JLS |
| C | máximo soportado | `true` | A y B fallaron: se salva lo parseable |

Subir el nivel nunca rompe sintaxis antigua, de modo que la cascada sólo avanza hacia arriba. El
resultado de cada intento queda en `environment.attempts[]`.

## Códigos de salida

| Código | Significado | Tratamiento en Python |
|---|---|---|
| 0 | modelo construido (posiblemente parcial) | `status="ok"` |
| 2 | uso incorrecto | `status="error"` |
| 3 | JDK menor de 17 | `status="error"` (mensaje accionable) |
| 4 | `--project` inexistente | `status="error"` |
| 5 | sin archivos Java | `status="error"` (el repo no aporta señal) |
| 6 | todas las estrategias fallaron | `status="error"` |
| 7 | error de E/S al escribir el JSON | `status="error"` |
| 8 | fallo interno inesperado | `status="error"` |

En todos los casos el pipeline de minería degrada a `tree-sitter` y continúa.
