# Golden del documento Spoon

`sample_java_repo.json` es el documento que produce `spoon-analyzer` sobre
`tests/fixtures/java/sample_java_repo`, revisado una vez y congelado como
referencia de contrato.

## Regenerarlo

Requiere JDK 17+ y el JAR construido (`java/spoon-analyzer/build.ps1` o
`build.sh`):

```bash
python tools/spoon/regenerate_golden.py
```

El script:

1. resuelve el JAR con la misma precedencia que el cliente
   (`tools/spoon/` → `$DYNAMTESTS_SPOON_JAR`), y falla con un mensaje claro si no
   existe;
2. analiza `tests/fixtures/java/sample_java_repo` sin caché;
3. escribe el documento con `--pretty` en este directorio.

## Cómo se compara

`I-SPN-01` compara **conjuntos**, no bytes:

* igualdad de `schema_version`;
* igualdad del conjunto ordenado de `files[].path`;
* igualdad del conjunto ordenado de `types[].qualified_name`;
* igualdad de los contadores de `stats`.

Cualquier diferencia en esos conjuntos es un cambio de contrato: hay que
actualizar este README, el contrato de
[`docs/_sections/05_spoon_layer.md`](../../../docs/_sections/05_spoon_layer.md) y el
plan de la tarea, **no** "arreglar" el test.
