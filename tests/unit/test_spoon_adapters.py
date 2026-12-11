"""Unit tests for the Spoon adapters (``U-SPA-*``).

Target
------
[`spoon_adapters.py`](spoon_adapters.py:1): translation of the Spoon document
into the ``ClassParser`` shape, the additive ``spoon_context`` merge, dependency
grouping and arity/type-aware overload resolution.

The tests are pure: they run on hand-written documents built by
``tests/helpers/spoon_helpers.py`` and never import ``tree_sitter``.
"""

from __future__ import annotations

import copy
import json

import pytest

import spoon_adapters
import spoon_analyzer
from helpers.spoon_helpers import (
    focal_context_document,
    make_file,
    make_method,
    make_spoon_document,
    make_type,
)

pytestmark = pytest.mark.unit

FOCAL_CONTEXT = "com.eljavatar.focals.FocalContext"


@pytest.fixture
def document():
    """Realistic document for the ``sample_java_repo`` fixture."""
    return focal_context_document()


@pytest.fixture
def index(document):
    """Type index over :func:`document`."""
    return spoon_adapters.build_type_index(document)


def _focal_type(index):
    return index.types[FOCAL_CONTEXT]


def _metadata_method(metadata, name):
    matches = [method for method in metadata["methods"] if method["method_name"] == name]
    assert len(matches) == 1, f"expected exactly one {name!r} in {metadata['methods']}"
    return matches[0]


# ---------------------------------------------------------------------------
# U-SPA-01 .. U-SPA-06: ClassParser parity
# ---------------------------------------------------------------------------
def test_u_spa_01_class_metadata_key_set_matches_class_parser(index):
    """U-SPA-01: the translated class exposes exactly the ``ClassParser`` keys."""
    metadata = spoon_adapters.to_class_parser_metadata(index, _focal_type(index))
    assert set(metadata) == set(spoon_adapters.CLASS_METADATA_KEYS)


def test_u_spa_02_inheritance_text_normalisation(index):
    """U-SPA-02: ``extends``/``implements`` use the literals observed by U-AST-02."""
    metadata = spoon_adapters.to_class_parser_metadata(index, _focal_type(index))
    assert metadata["superclass"] == "extends Parent"
    assert metadata["interfaces"] == "implements IAction, Clonable"

    bare = make_type("com.example.Plain", "Plain")
    bare_index = spoon_adapters.build_type_index(make_spoon_document([make_file("src/Plain.java", [bare])]))
    bare_metadata = spoon_adapters.to_class_parser_metadata(bare_index, bare_index.types["com.example.Plain"])
    assert bare_metadata["superclass"] == ""
    assert bare_metadata["interfaces"] == ""


def test_u_spa_03_class_signature_is_the_source_header(index):
    """U-SPA-03: ``class_signature`` is the literal pinned by U-AST-02."""
    metadata = spoon_adapters.to_class_parser_metadata(index, _focal_type(index))
    assert metadata["class_signature"] == (
        "public class FocalContext extends Parent implements IAction, Clonable"
    )


def test_u_spa_04_fields_keep_class_parser_shape(index):
    """U-SPA-04: ``(var_name, type, modifier)`` matches the values of U-AST-03."""
    metadata = spoon_adapters.to_class_parser_metadata(index, _focal_type(index))
    triplets = [(field["var_name"], field["type"], field["modifier"]) for field in metadata["fields"]]
    assert triplets == [
        ("ext01", "ExternalContext01", "private"),
        ("fromSamePackExt01", "SamePackageExternal01", "private"),
    ]
    assert metadata["fields"][0]["original_string"] == "private ExternalContext01 ext01;"
    assert set(metadata["fields"][0]) == {
        "original_string",
        "modifier",
        "field_use_mockito_annotations",
        "type",
        "declarator",
        "var_name",
    }


def test_u_spa_05_parameters_format_matches_named_signature(index):
    """U-SPA-05: ``parameters`` is ``name(type, ...)`` and types are preserved."""
    metadata = spoon_adapters.to_class_parser_metadata(index, _focal_type(index))
    method = _metadata_method(metadata, "doSomething")
    assert method["parameters"] == (
        "doSomething(Map.Entry<String,@NullableString>, List<ExternalContext01>, "
        "ExternalContext01, Map.Entry<String,ExternalContext01>, Object[])"
    )
    assert method["parameters_list"] == [
        "Map.Entry<String,@NullableString>",
        "List<ExternalContext01>",
        "ExternalContext01",
        "Map.Entry<String,ExternalContext01>",
        "Object[]",
    ]


def test_u_spa_06_full_signature_parameters_is_types_only(index):
    """U-SPA-06: ``full_signature_parameters`` follows the dependency-extraction format."""
    metadata = spoon_adapters.to_class_parser_metadata(index, _focal_type(index))
    method = _metadata_method(metadata, "doSomething")
    assert method["full_signature_parameters"] == (
        "public String doSomething(Map.Entry<String,@NullableString>, List<ExternalContext01>, "
        "ExternalContext01, Map.Entry<String,ExternalContext01>, Object[])"
    )
    # The constructor form has no return type and keeps the class name.
    assert method["is_constructor"] is False
    constructor = _metadata_method(metadata, "FocalContext")
    assert constructor["is_constructor"] is True
    assert constructor["full_signature_parameters"] == "public FocalContext()"


# ---------------------------------------------------------------------------
# U-SPA-07 .. U-SPA-09: additive merge and dependency grouping
# ---------------------------------------------------------------------------
def test_u_spa_07_merge_is_strictly_additive(index):
    """U-SPA-07: ``spoon_context`` never replaces or removes existing keys."""
    method = _focal_type(index)["methods"][0]
    context = spoon_adapters.build_spoon_context(index, _focal_type(index), method)
    original = {
        "method_name": "doSomething",
        "parameters": "doSomething(int)",
        "parameters_list": ["int"],
        "body": "public String doSomething(int val) { return helper(val); }",
        "nested": {"keep": [1, 2, 3]},
    }
    snapshot = copy.deepcopy(original)

    merged = spoon_adapters.merge_focal_context(original, context)

    assert original == snapshot  # the input is not mutated
    assert merged["spoon_context"] is context
    for key, value in snapshot.items():
        assert merged[key] == value
    assert spoon_adapters.merge_focal_context(original, None) == snapshot


def test_u_spa_08_unresolved_invocations_are_reported_without_raising(index):
    """U-SPA-08: an unresolved call has no declaring type and lowers the confidence."""
    method = _focal_type(index)["methods"][0]
    unresolved = [
        invocation for invocation in method["invocations"] if invocation["resolution"] == "UNRESOLVED"
    ]
    assert len(unresolved) == 1
    assert unresolved[0]["declaring_type"] is None
    assert unresolved[0]["confidence"] != "EXACT"

    context = spoon_adapters.build_spoon_context(index, _focal_type(index), method)
    assert context["summary"]["unresolved"] == 1
    assert context["unresolved_invocations"] == ["missingMethod"]


def test_u_spa_09_dependencies_are_grouped_by_declaring_type(index):
    """U-SPA-09: only PROJECT/EXTERNAL invocations feed ``method_dependencies_by_class``."""
    method = _focal_type(index)["methods"][0]
    grouped = spoon_adapters.group_dependencies_by_class(method)

    assert set(grouped) == {"com.eljavatar.focals.SamePackageExternal01"}
    assert set(grouped["com.eljavatar.focals.SamePackageExternal01"]) == {"getSomeStrFromSamePackExt01()"}
    assert grouped["com.eljavatar.focals.SamePackageExternal01"]["getSomeStrFromSamePackExt01()"] == {
        "method_name": "getSomeStrFromSamePackExt01",
        "parameters_list": [],
    }
    # INTERNAL and UNRESOLVED invocations are excluded on purpose.
    assert FOCAL_CONTEXT not in grouped
    assert all("missingMethod" not in signatures for signatures in grouped.values())


# ---------------------------------------------------------------------------
# U-SPA-10 .. U-SPA-11: overload resolution
# ---------------------------------------------------------------------------
def _overload(parameter_type: str):
    return make_method("compute", parameter_types=[parameter_type], parameter_names=["value"])


def test_u_spa_10_resolve_overload_uses_arity_and_type():
    """U-SPA-10: ``compute(long)`` resolves to the ``long`` declaration."""
    focal_methods = [_overload("String"), _overload("long")]
    resolved = spoon_adapters.resolve_overload(focal_methods, "compute(long)")
    assert resolved is focal_methods[1]
    # Spoon schema uses ``parameter_types``; the ClassParser schema uses
    # ``parameters_list`` and ``resolve_overload`` accepts both.
    assert resolved["parameter_types"] == ["long"]
    translated = spoon_adapters.spoon_method_to_metadata(
        spoon_adapters.build_type_index(make_spoon_document()), resolved, "com.example.Compute"
    )
    assert translated["parameters_list"] == ["long"]

    # Wrapper equivalence also resolves (int vs Integer).
    boxed = [make_method("compute", parameter_types=["Integer"], parameter_names=["value"])]
    assert spoon_adapters.resolve_overload(boxed, "compute(int)") is boxed[0]


def test_u_spa_11_resolve_overload_rejects_ambiguity():
    """U-SPA-11: no candidate or a tie returns ``None`` instead of guessing."""
    assert spoon_adapters.resolve_overload([_overload("String")], "compute()") is None

    ambiguous = [_overload("unknownType"), _overload("unknownType")]
    assert spoon_adapters.resolve_overload(ambiguous, "compute(somethingElse)") is None

    mixed = [_overload("String"), _overload("Integer")]
    assert spoon_adapters.resolve_overload(mixed, "compute(unknownType)") is None


# ---------------------------------------------------------------------------
# U-SPA-12 .. U-SPA-13: determinism and context contract
# ---------------------------------------------------------------------------
def test_u_spa_12_translation_is_deterministic_and_schema_valid(document, index):
    """U-SPA-12: repeated translation and serialization are byte-identical."""
    first = spoon_adapters.to_class_parser_metadata(index, _focal_type(index))
    second = spoon_adapters.to_class_parser_metadata(index, _focal_type(index))
    assert first == second

    serialized_once = json.dumps(document)
    serialized_twice = json.dumps(document)
    assert serialized_once == serialized_twice
    assert spoon_analyzer.validate_document(document) is document


def test_u_spa_13_context_exposes_body_contract(index):
    """U-SPA-13: the context carries body line range, hash and declaring type."""
    type_entry = _focal_type(index)
    method = type_entry["methods"][0]
    context = spoon_adapters.build_spoon_context(index, type_entry, method)

    assert context["declaring_type"] == FOCAL_CONTEXT
    assert context["file"] == "src/main/com/eljavatar/focals/FocalContext.java"
    assert context["body_present"] is True
    assert (context["body_start_line"], context["body_end_line"]) == (28, 35)
    assert context["body_sha1"] == "deadbeef"
    assert context["signature"].startswith(
        "doSomething(Map.Entry<String,@NullableString>, List<ExternalContext01>"
    )
    assert context["signature"].endswith("Object[])")
    assert context["summary"]["total"] == 3

    # ``compare_types`` reports parity with the tree-sitter view (verify mode).
    comparison = spoon_adapters.compare_types(
        index,
        {
            "class_name": "FocalContext",
            "class_signature": "public class FocalContext extends Parent implements IAction, Clonable",
            "methods": [{"method_name": "doSomething"}],
            "fields": [{"var_name": "ext01"}],
        },
    )
    assert comparison["found_in_spoon"] is True
    assert comparison["signature_equal"] is True
    # Every tree-sitter method exists in Spoon; Spoon additionally reports the
    # constructors that ClassParser keeps in the same ``methods`` list.
    assert comparison["tree_sitter_only_methods"] == []
    assert "FocalContext" in comparison["spoon_only_methods"]
