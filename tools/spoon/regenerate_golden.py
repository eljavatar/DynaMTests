"""Regenera el documento golden de Spoon para ``sample_java_repo``.

Uso:
    python tools/spoon/regenerate_golden.py

Requiere JDK 17+ y el JAR construido (``java/spoon-analyzer/build.ps1`` o
``build.sh``). Escribe ``tests/fixtures/spoon/golden/sample_java_repo.json``.

El golden congela el contrato del documento (rutas, tipos y contadores); las
pruebas lo comparan por conjuntos, no por bytes.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT))

from spoon_analyzer import (  # noqa: E402  (necesita el sys.path de arriba)
    SpoonConfig,
    analyze_repo_safely,
    resolve_jar,
)

FIXTURE = REPO_ROOT / "tests" / "fixtures" / "java" / "sample_java_repo"
GOLDEN = REPO_ROOT / "tests" / "fixtures" / "spoon" / "golden" / "sample_java_repo.json"


def main() -> int:
    """Analiza el fixture y escribe el golden revisado."""
    jar = resolve_jar(SpoonConfig(enabled=True), REPO_ROOT)
    if jar is None:
        print("ERROR: no spoon-analyzer jar found. Build it first (java/spoon-analyzer/build.ps1).")
        return 1

    config = SpoonConfig(enabled=True, jar_path=str(jar), cache_dir=None, timeout_s=900)
    result = analyze_repo_safely(FIXTURE, "sample_java_repo", None, config)
    if not result.ok:
        print(f"ERROR: Spoon analysis failed: {result.status} ({result.error_detail})")
        return 2

    GOLDEN.parent.mkdir(parents=True, exist_ok=True)
    GOLDEN.write_text(json.dumps(result.data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Golden written: {GOLDEN}")
    print(json.dumps(result.data.get("stats", {}), indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
