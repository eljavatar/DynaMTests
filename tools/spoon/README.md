# `tools/spoon` — distribución del analizador

Aquí vive el artefacto que consume [`spoon_analyzer.py`](spoon_analyzer.py:1).

```text
tools/spoon/
├── spoon-analyzer-1.0.0-shaded.jar          # artefacto (Git LFS)
├── spoon-analyzer-1.0.0-shaded.jar.sha256   # checksum de integridad
├── README.md                                # este archivo
└── regenerate_golden.py                     # regenera el golden de pruebas
```

## Construirlo

Desde la raíz del repositorio:

```powershell
powershell -ExecutionPolicy Bypass -File java\spoon-analyzer\build.ps1
```

```bash
bash java/spoon-analyzer/build.sh
```

Ambos scripts compilan `java/spoon-analyzer` con Maven, copian el JAR sombreado
aquí y escriben el `.sha256`.

Requisitos: **JDK 17+** y **Maven 3.9+**. Spoon 11.x está compilado a bytecode 17;
un JDK 11 produce `UnsupportedClassVersionError` (el analizador lo detecta y
devuelve el código 3).

## Cómo lo encuentra el pipeline

Precedencia en [`resolve_jar()`](spoon_analyzer.py:1):

1. `--spoon_jar <ruta>` (flag de [`find_map_tests_cases_from_repo.py`](find_map_tests_cases_from_repo.py:798));
2. variable de entorno `DYNAMTESTS_SPOON_JAR`;
3. `tools/spoon/spoon-analyzer-*-shaded.jar` (se elige la versión más alta).

Si ninguno existe, el estado es `unavailable`: se registra una vez y el minado
continúa con tree-sitter.

## Actualizar la versión de Spoon

1. Cambiar `spoon.version` en `java/spoon-analyzer/pom.xml`.
2. Ajustar `SHADED_NAME` en los scripts de build y el nombre versionado aquí.
3. Reconstruir y actualizar el checksum.
4. Regenerar el golden:

   ```bash
   python tools/spoon/regenerate_golden.py
   ```

5. Ejecutar `python -m pytest -m requires_java -q` y el bloque completo
   (`python -m pytest -q`).

## Notas

* El JAR está excluido de la difusión normal por tamaño (~40 MB); se versiona con
  Git LFS según [`.gitattributes`](.gitattributes:1).
* El checksum permite verificar la integridad tras un `git lfs pull`:

  ```powershell
  Get-FileHash -Algorithm SHA256 tools\spoon\spoon-analyzer-1.0.0-shaded.jar
  ```
