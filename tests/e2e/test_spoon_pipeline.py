"""End-to-end tests of the Spoon layer (``E-04`` and ``E-05``).

* **E-05** (always runs, no JDK): stage 1 with Spoon disabled is byte-identical
  to stage 1 without the layer. This is the regression that protects the whole
  pipeline from an accidental change while the layer is off.
* **E-04** (``requires_java``): stage 1 with a real Spoon document attached still
  returns the same 7-tuple, still exports the same five top-level keys, and the
  only difference against E-05 is the namespaced ``spoon_context`` block.

The module duplicates the tiny hermetic helpers of
[`tests/integration/test_spoon_analysis.py`](tests/integration/test_spoon_analysis.py:1)
instead of growing ``conftest.py``: e2e modules keep their helpers local in this
repository (see ``tests/README.md`` §5).
"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any, Dict

import pytest

import spoon_analyzer

pytestmark = [pytest.mark.e2e]

PROJECT_TEST_RELATIVE = "src/test/com/eljavatar/focals/FocalContextTest.java"
REPO = {"repo_id": "123", "url": "https://example.invalid/sample-repo"}
BASELINE_TUPLE = (1, 7, 1, 4, True, True, False)


def _run_stage1(fm_repo_module, monkeypatch, project: Path, output: Path, spoon=None):
    """Run stage 1 with a fake ``grep`` and the project folder as a child of root."""
    root = project.parent
    listing = f"{project.name}/{PROJECT_TEST_RELATIVE}\n"

    def _fake_check_output(*_args: Any, **_kwargs: Any) -> bytes:
        return listing.encode("ascii")

    monkeypatch.setattr(fm_repo_module.subprocess, "check_output", _fake_check_output)
    monkeypatch.chdir(root)
    return fm_repo_module.find_map_test_cases(str(root), "java", str(output), REPO, False, spoon=spoon)


def _read(output: Path) -> Dict[str, str]:
    """Return ``{file name: raw text}`` for the exported JSONs."""
    return {path.name: path.read_text(encoding="utf-8") for path in sorted(output.glob("*.json"))}


def _strip_spoon_context(value: Any) -> Any:
    """Recursively remove ``spoon_context`` (the only allowed difference)."""
    if isinstance(value, dict):
        return {key: _strip_spoon_context(item) for key, item in value.items() if key != "spoon_context"}
    if isinstance(value, list):
        return [_strip_spoon_context(item) for item in value]
    return value


def test_e_05_disabled_layer_is_byte_identical(
    java_tmp_tree: Path, tmp_path: Path, fm_repo_module, monkeypatch, spoon_disabled_config
):
    """E-05: ``SpoonConfig(enabled=False)`` and ``spoon=None`` produce identical files."""
    without_layer = tmp_path / "without"
    without_layer.mkdir()
    result_without = _run_stage1(fm_repo_module, monkeypatch, java_tmp_tree, without_layer)
    assert result_without == BASELINE_TUPLE

    disabled_result = spoon_analyzer.analyze_repo_safely(
        java_tmp_tree, REPO["repo_id"], None, spoon_disabled_config
    )
    assert disabled_result.status == "disabled"

    with_layer_off = tmp_path / "disabled"
    with_layer_off.mkdir()
    result_disabled = _run_stage1(fm_repo_module, monkeypatch, java_tmp_tree, with_layer_off, spoon=disabled_result)
    assert result_disabled == BASELINE_TUPLE

    assert _read(with_layer_off) == _read(without_layer)


@pytest.mark.requires_java
def test_e_04_real_spoon_document_keeps_the_pipeline_contract(
    spoon_document_fixture, java_tmp_tree: Path, tmp_path: Path, fm_repo_module, monkeypatch
):
    """E-04: a real Spoon document changes nothing except the added context."""
    plain_output = tmp_path / "plain"
    plain_output.mkdir()
    assert _run_stage1(fm_repo_module, monkeypatch, java_tmp_tree, plain_output) == BASELINE_TUPLE

    spoon_result = spoon_analyzer.SpoonResult(status="ok", data=spoon_document_fixture, mode="enrich")
    enriched_output = tmp_path / "enriched"
    enriched_output.mkdir()
    assert _run_stage1(fm_repo_module, monkeypatch, java_tmp_tree, enriched_output, spoon=spoon_result) == BASELINE_TUPLE

    plain = {name: json.loads(text) for name, text in _read(plain_output).items()}
    enriched = {name: json.loads(text) for name, text in _read(enriched_output).items()}

    assert sorted(plain) == sorted(enriched)
    assert any("spoon_context" in document["focal_method"] for document in enriched.values())
    for name, document in enriched.items():
        assert set(document) == {"test_class", "test_case", "focal_class", "focal_method", "repository"}
        assert json.dumps(_strip_spoon_context(document), sort_keys=True) == json.dumps(plain[name], sort_keys=True)
