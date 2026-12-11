"""Integration tests for the Spoon layer (``I-SPN-*``).

Coverage
--------
* **Document contract** (I-SPN-01): schema, counters, every ``src/main`` file and
  the ``FocalContext`` hierarchy.
* **Declared types and nesting** (I-SPN-02): several types per file, static
  nested vs inner class.
* **Project-wide inheritance** (I-SPN-03): ``subtypes_in_project`` and
  ``subtypes_by_supertype`` on a dedicated fixture project.
* **Tolerance** (I-SPN-04, I-SPN-05): unresolved imports and a syntactically
  broken file do not abort the analysis.
* **Compliance cascade** (I-SPN-06): a ``pom.xml`` declaring Java 8 with a
  ``record`` forces the second attempt.
* **Stage-1 integration** (I-SPN-07..I-SPN-12): the mining output keeps exactly
  the same schema and bytes once ``spoon_context`` is removed, and every failure
  mode degrades without breaking the 7-tuple returned by ``find_map_test_cases``.

Hermeticity
-----------
Everything runs over ``tmp_path`` copies of the repository fixtures. Tests that
need the JAR are marked ``requires_java`` and skip cleanly when the toolchain is
absent.
"""

from __future__ import annotations

import dataclasses
import json
import shutil
from pathlib import Path
from typing import Any, Dict

import pytest

import spoon_analyzer

pytestmark = [pytest.mark.integration]

PROJECT_TEST_RELATIVE = "src/test/com/eljavatar/focals/FocalContextTest.java"
REPO = {"repo_id": "123", "url": "https://example.invalid/sample-repo"}
BASELINE_TUPLE = (1, 7, 1, 4, True, True, False)
EXPORT_KEYS = {"test_class", "test_case", "focal_class", "focal_method", "repository"}
FOCAL_METHOD_KEYS = {
    "body",
    "parameters",
    "parameters_list",
    "method_name",
    "class_private_deps_used",
    "class_non_private_deps_used",
    "signatures_of_external_dependencies",
    "external_dependencies",
}


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------
def _type_entry(document: Dict[str, Any], simple_name: str) -> Dict[str, Any]:
    """Return the single type with ``simple_name`` in the document."""
    matches = [
        type_entry
        for file_entry in document.get("files") or []
        for type_entry in file_entry.get("types") or []
        if type_entry.get("simple_name") == simple_name
    ]
    assert len(matches) == 1, f"expected exactly one type named {simple_name!r}, got {len(matches)}"
    return matches[0]


def _file_entry(document: Dict[str, Any], suffix: str) -> Dict[str, Any]:
    """Return the file entry whose path ends with ``suffix``."""
    matches = [file_entry for file_entry in document.get("files") or [] if file_entry["path"].endswith(suffix)]
    assert len(matches) == 1, f"expected exactly one file ending with {suffix!r}, got {len(matches)}"
    return matches[0]


def _analyze(config, root: Path, repo_id: str = "fixture") -> Dict[str, Any]:
    """Run the real analyzer and skip the test when Spoon cannot run at all."""
    result = spoon_analyzer.analyze_repo_safely(root, repo_id, None, config)
    if not result.ok:
        pytest.skip(f"Spoon analysis unavailable: {result.status} ({result.error_detail})")
    return result.data


def _write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def _strip_spoon_context(value: Any) -> Any:
    """Recursively drop ``spoon_context`` so two outputs can be compared."""
    if isinstance(value, dict):
        return {
            key: _strip_spoon_context(item)
            for key, item in value.items()
            if key != "spoon_context"
        }
    if isinstance(value, list):
        return [_strip_spoon_context(item) for item in value]
    return value


def _run_stage1(fm_repo_module, monkeypatch, project: Path, output: Path, spoon=None, resolve=False):
    """Run stage 1 hermetically: fake ``grep`` output and the project as root child."""
    root = project.parent
    listing = f"{project.name}/{PROJECT_TEST_RELATIVE}\n"

    def _fake_check_output(*_args: Any, **_kwargs: Any) -> bytes:
        return listing.encode("ascii")

    monkeypatch.setattr(fm_repo_module.subprocess, "check_output", _fake_check_output)
    monkeypatch.chdir(root)
    return fm_repo_module.find_map_test_cases(
        str(root), "java", str(output), REPO, False,
        spoon=spoon, spoon_resolve_overloads=resolve,
    )


def _read_documents(output: Path) -> Dict[str, Dict[str, Any]]:
    """Read every exported ``*.json`` of a stage-1 output directory."""
    return {
        path.name: json.loads(path.read_text(encoding="utf-8"))
        for path in sorted(output.glob("*.json"))
    }


# ---------------------------------------------------------------------------
# I-SPN-01 .. I-SPN-03: document contract, nesting and inheritance
# ---------------------------------------------------------------------------
@pytest.mark.requires_java
def test_i_spn_01_document_contract_for_the_fixture_project(
    spoon_document_fixture, spoon_golden, repo_root: Path
):
    """I-SPN-01: schema, counters, files and the ``FocalContext`` hierarchy."""
    document = spoon_document_fixture
    assert document["schema_version"] == "1.0.0"
    assert spoon_analyzer.validate_document(document) is document

    stats = document["stats"]
    assert stats["invocations_total"] == stats["invocations_resolved"] + stats["invocations_unresolved"]
    assert sum(file_entry["declared_type_count"] for file_entry in document["files"]) == stats["types"]
    assert stats["files_parsed"] >= 10  # the ten src/main files of sample_java_repo

    focal = _type_entry(document, "FocalContext")
    assert focal["kind"] == "CLASS"
    assert focal["signature"].startswith("public class FocalContext")
    assert focal["superclass"]["simple_name"] == "Parent"
    assert focal["superclass"]["resolved"] is False
    assert {interface["simple_name"] for interface in focal["interfaces"]} >= {"IAction", "Clonable"}
    assert len(focal["constructors"]) >= 2
    assert {method["name"] for method in focal["methods"]} >= {"doSomething", "callSomeMethod", "runSomeVoid"}

    # Golden comparison is set-based (never byte-based): see the golden README.
    golden_path = repo_root / "tests" / "fixtures" / "spoon" / "golden" / "sample_java_repo.json"
    if golden_path.is_file():
        assert spoon_golden["schema_version"] == document["schema_version"]
        assert sorted(item["path"] for item in spoon_golden["files"]) == sorted(
            item["path"] for item in document["files"]
        )
        assert sorted(spoon_golden["index"]["types_by_qualified_name"]) == sorted(
            document["index"]["types_by_qualified_name"]
        )


@pytest.mark.requires_java
def test_i_spn_02_declares_nested_and_inner_types(spoon_config, repo_root: Path, tmp_path: Path):
    """I-SPN-02: several types per file plus ``is_nested``/``is_inner`` are reported."""
    project = repo_root / "tests" / "fixtures" / "spoon" / "inheritance_project"
    document = _analyze(spoon_config, project, "inheritance")

    holder = _type_entry(document, "Holder")
    assert holder["kind"] == "CLASS"

    nested = _type_entry(document, "Nested")
    assert nested["is_nested"] is True
    assert nested["is_inner"] is False  # static nested class
    assert nested["enclosing_type"] == holder["qualified_name"]

    inner = _type_entry(document, "Inner")
    assert inner["is_nested"] is True
    assert inner["is_inner"] is True
    assert inner["enclosing_type"] == holder["qualified_name"]

    holder_file = _file_entry(document, "com/example/Holder.java")
    assert holder_file["declared_type_count"] == 3
    assert holder_file["top_level_types"] == [holder["qualified_name"]]


@pytest.mark.requires_java
def test_i_spn_03_project_wide_inheritance_index(spoon_config, repo_root: Path):
    """I-SPN-03: ``subtypes_in_project`` and ``subtypes_by_supertype`` are consistent."""
    project = repo_root / "tests" / "fixtures" / "spoon" / "inheritance_project"
    document = _analyze(spoon_config, project, "inheritance")

    base = _type_entry(document, "Base")
    derived = _type_entry(document, "Derived")

    assert derived["superclass"]["simple_name"] == "Base"
    assert derived["superclass"]["resolved"] is True
    assert derived["supertypes_in_project"] == [base["qualified_name"]]
    assert base["subtypes_in_project"] == [derived["qualified_name"]]
    assert document["index"]["subtypes_by_supertype"][base["qualified_name"]] == [derived["qualified_name"]]


# ---------------------------------------------------------------------------
# I-SPN-04 .. I-SPN-06: tolerance and compliance cascade
# ---------------------------------------------------------------------------
@pytest.mark.requires_java
def test_i_spn_04_unresolved_imports_do_not_abort(spoon_config, java_tmp_tree: Path):
    """I-SPN-04: a missing third-party library only lowers resolution quality."""
    _write(
        java_tmp_tree / "src" / "main" / "com" / "eljavatar" / "focals" / "ImportsMissing.java",
        "package com.eljavatar.focals;\n\n"
        "import org.inexistent.Thing;\n\n"
        "public class ImportsMissing {\n"
        "    public Thing build() {\n"
        "        return new Thing();\n"
        "    }\n"
        "}\n",
    )

    document = _analyze(spoon_config, java_tmp_tree, "unresolved")
    entry = _file_entry(document, "ImportsMissing.java")
    assert entry["parse_status"] == "OK"
    assert document["stats"]["types_unresolved"] > 0


@pytest.mark.requires_java
def test_i_spn_05_broken_file_is_dropped_but_the_rest_is_kept(
    spoon_config, java_tmp_tree: Path, broken_java_source: Path
):
    """I-SPN-05: a syntax error is isolated to its file and reported as a diagnostic."""
    destination = java_tmp_tree / "src" / "main" / "com" / "eljavatar" / "broken" / "BrokenClass.java"
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(broken_java_source, destination)

    document = _analyze(spoon_config, java_tmp_tree, "broken")
    entry = _file_entry(document, "BrokenClass.java")
    assert entry["parse_status"] in {"SYNTAX_ERROR_DROPPED", "NOT_IN_MODEL"}
    assert document["stats"]["files_dropped"] >= 1
    assert any(
        diagnostic["kind"] == "SYNTAX_ERROR" and diagnostic["file"].endswith("BrokenClass.java")
        for diagnostic in document["diagnostics"]
    )
    # The rest of the project is still analysed.
    assert _type_entry(document, "FocalContext")["kind"] == "CLASS"


@pytest.mark.requires_java
def test_i_spn_06_compliance_cascade_recovers_from_a_low_declared_level(
    spoon_config, repo_root: Path
):
    """I-SPN-06: ``pom.xml`` says Java 8 but the code uses ``record`` -> attempt 2 wins."""
    project = repo_root / "tests" / "fixtures" / "spoon" / "compat_project"
    document = _analyze(spoon_config, project, "compat")

    environment = document["environment"]
    attempts = environment["attempts"]
    assert len(attempts) >= 2
    assert attempts[0]["outcome"] == "FAILED"
    assert attempts[0]["compliance_level"] == 8
    assert environment["compliance_level_effective"] > 8
    assert document["stats"]["files_dropped"] == 0
    assert _type_entry(document, "Modern")["kind"] == "CLASS"


# ---------------------------------------------------------------------------
# I-SPN-07 .. I-SPN-12: stage-1 integration and degradation
# ---------------------------------------------------------------------------
@pytest.mark.requires_java
def test_i_spn_07_enrich_keeps_the_export_schema(
    spoon_document_fixture, java_tmp_tree: Path, tmp_path: Path, fm_repo_module, monkeypatch
):
    """I-SPN-07: ``spoon_context`` is additive and the 7-tuple is unchanged."""
    spoon_result = spoon_analyzer.SpoonResult(status="ok", data=spoon_document_fixture, mode="enrich")
    output = tmp_path / "output"
    output.mkdir()

    result = _run_stage1(fm_repo_module, monkeypatch, java_tmp_tree, output, spoon=spoon_result)
    assert result == BASELINE_TUPLE

    documents = _read_documents(output)
    assert len(documents) == 4
    for document in documents.values():
        assert set(document) == EXPORT_KEYS
        for key in FOCAL_METHOD_KEYS:
            assert key in document["focal_method"], key
    assert any("spoon_context" in document["focal_method"] for document in documents.values())


@pytest.mark.requires_java
def test_i_spn_08_enrich_is_byte_identical_after_removing_the_context(
    spoon_document_fixture, java_tmp_tree: Path, tmp_path: Path, fm_repo_module, monkeypatch
):
    """I-SPN-08: apart from ``spoon_context`` the mining output does not change."""
    plain_output = tmp_path / "plain"
    plain_output.mkdir()
    plain = _run_stage1(fm_repo_module, monkeypatch, java_tmp_tree, plain_output)
    assert plain == BASELINE_TUPLE

    spoon_result = spoon_analyzer.SpoonResult(status="ok", data=spoon_document_fixture, mode="enrich")
    enriched_output = tmp_path / "enriched"
    enriched_output.mkdir()
    enriched = _run_stage1(fm_repo_module, monkeypatch, java_tmp_tree, enriched_output, spoon=spoon_result)
    assert enriched == BASELINE_TUPLE

    plain_documents = _read_documents(plain_output)
    enriched_documents = _read_documents(enriched_output)
    assert sorted(plain_documents) == sorted(enriched_documents)
    for name in plain_documents:
        assert json.dumps(_strip_spoon_context(enriched_documents[name]), sort_keys=True) == json.dumps(
            plain_documents[name], sort_keys=True
        ), name


def test_i_spn_09_timeout_degrades_to_tree_sitter(
    java_tmp_tree: Path, tmp_path: Path, fm_repo_module, monkeypatch
):
    """I-SPN-09: a Spoon timeout leaves the mining tuple and writes ``spoon_status.txt``."""
    output = tmp_path / "output"
    output.mkdir()
    timeout_result = spoon_analyzer.SpoonResult(
        status="timeout", error_detail="java -jar took too long", mode="enrich"
    )

    result = _run_stage1(fm_repo_module, monkeypatch, java_tmp_tree, output, spoon=timeout_result)

    assert result == BASELINE_TUPLE
    log_text = (output / "log.txt").read_text(encoding="utf-8")
    assert "Spoon: status=timeout" in log_text
    status_text = (output / "spoon_status.txt").read_text(encoding="utf-8")
    assert "status=timeout" in status_text


def test_i_spn_10_missing_jar_degrades_to_tree_sitter(
    java_tmp_tree: Path, tmp_path: Path, fm_repo_module, monkeypatch
):
    """I-SPN-10: an unavailable analyzer is reported once and never breaks the run."""
    output = tmp_path / "output"
    output.mkdir()
    unavailable = spoon_analyzer.SpoonResult(
        status="unavailable", error_detail="Spoon JAR not found", mode="enrich"
    )

    result = _run_stage1(fm_repo_module, monkeypatch, java_tmp_tree, output, spoon=unavailable)

    assert result == BASELINE_TUPLE
    log_text = (output / "log.txt").read_text(encoding="utf-8")
    assert log_text.count("Spoon: status=unavailable") == 1
    assert (output / "spoon_status.txt").is_file()


@pytest.mark.requires_java
def test_i_spn_11_cache_hit_end_to_end(spoon_config, java_tmp_tree: Path):
    """I-SPN-11: the second analysis of the same repository is served from cache."""
    cache_root = java_tmp_tree.parent / "spoon_cache"
    config = dataclasses.replace(spoon_config, cache_dir=str(cache_root))

    first = spoon_analyzer.analyze_repo_safely(java_tmp_tree, "repo-1", cache_root, config)
    second = spoon_analyzer.analyze_repo_safely(java_tmp_tree, "repo-1", cache_root, config)

    if not first.ok:
        pytest.skip(f"Spoon analysis unavailable: {first.status} ({first.error_detail})")
    assert first.cached is False
    assert second.cached is True
    assert second.data == first.data


@pytest.mark.requires_java
def test_i_spn_12_verify_mode_keeps_the_mining_output_untouched(
    spoon_document_fixture, java_tmp_tree: Path, tmp_path: Path, fm_repo_module, monkeypatch
):
    """I-SPN-12: ``verify`` writes a separate report and never enriches the JSONs."""
    plain_output = tmp_path / "plain"
    plain_output.mkdir()
    _run_stage1(fm_repo_module, monkeypatch, java_tmp_tree, plain_output)
    plain_documents = _read_documents(plain_output)

    verify_result = spoon_analyzer.SpoonResult(status="ok", data=spoon_document_fixture, mode="verify")
    verify_output = tmp_path / "verify"
    verify_output.mkdir()
    result = _run_stage1(fm_repo_module, monkeypatch, java_tmp_tree, verify_output, spoon=verify_result)

    assert result == BASELINE_TUPLE
    assert (verify_output / "spoon_validation.json").is_file()
    validation = json.loads((verify_output / "spoon_validation.json").read_text(encoding="utf-8"))
    assert validation["schema_version"] == "1.0.0"
    assert validation["comparisons"]

    verify_documents = _read_documents(verify_output)
    for name, document in verify_documents.items():
        assert "spoon_context" not in document["focal_method"]
        assert json.dumps(document, sort_keys=True) == json.dumps(plain_documents[name], sort_keys=True)
