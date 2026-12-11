"""Builders and helpers for the Spoon layer tests.

The helpers are deliberately dependency-free: they produce synthetic documents
with the same shape as ``spoon-analyzer`` output so unit tests can exercise
[`spoon_adapters.py`](spoon_adapters.py:1) and [`spoon_analyzer.py`](spoon_analyzer.py:1)
without a JVM or a JAR.

Nothing here is imported by production code and nothing writes outside
``tmp_path``.
"""

from __future__ import annotations

import copy
import json
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence

SCHEMA_VERSION = "1.0.0"


# ---------------------------------------------------------------------------
# Document builders
# ---------------------------------------------------------------------------
def make_type_ref(
    qualified_name: str, simple_name: Optional[str] = None, resolved: bool = False, implicit: bool = False
) -> Dict[str, Any]:
    """Build a ``TypeRef`` entry."""
    return {
        "qualified_name": qualified_name,
        "simple_name": simple_name if simple_name is not None else qualified_name.split(".")[-1],
        "resolved": resolved,
        "implicit": implicit,
    }


def make_invocation(
    name: str,
    argument_types: Sequence[str] = (),
    declaring_type: Optional[str] = None,
    resolved_signature: Optional[str] = None,
    resolution: str = "UNRESOLVED",
    confidence: str = "UNKNOWN",
    target_type: Optional[Dict[str, Any]] = None,
    on_field: Optional[str] = None,
    is_static: bool = False,
    line: int = 1,
    column: int = 1,
) -> Dict[str, Any]:
    """Build an ``InvocationEntry``."""
    return {
        "name": name,
        "argument_types": list(argument_types),
        "target_type": target_type,
        "declaring_type": declaring_type,
        "resolved_signature": resolved_signature,
        "is_static": is_static,
        "on_field": on_field,
        "resolution": resolution,
        "confidence": confidence,
        "line": line,
        "column": column,
    }


def make_method(
    name: str,
    parameter_types: Sequence[str] = (),
    parameter_names: Optional[Sequence[str]] = None,
    modifiers: Sequence[str] = ("public",),
    return_type: Optional[Dict[str, Any]] = None,
    is_constructor: bool = False,
    annotations: Sequence[str] = (),
    invocations: Optional[Sequence[Dict[str, Any]]] = None,
    body_lines: Optional[Sequence[int]] = None,
    body_sha1: Optional[str] = None,
) -> Dict[str, Any]:
    """Build a ``MethodEntry`` with the same keys the Java writer emits."""
    names = list(parameter_names) if parameter_names is not None else [
        f"arg{index}" for index in range(len(parameter_types))
    ]
    parameters = [
        {
            "name": parameter_name,
            "type": parameter_type,
            "type_source": "REFERENCE",
            "resolved": False,
            "varargs": False,
        }
        for parameter_name, parameter_type in zip(names, parameter_types)
    ]
    with_names = ", ".join(
        f"{parameter_type} {parameter_name}"
        for parameter_type, parameter_name in zip(parameter_types, names)
    )
    types_only = ", ".join(parameter_types)
    return_type_text = ""
    if return_type is not None and not is_constructor:
        return_type_text = f"{return_type.get('simple_name')} "
    modifier_prefix = (" ".join(modifiers) + " ") if modifiers else ""
    start_line, end_line = (-1, -1)
    if body_lines:
        start_line, end_line = int(body_lines[0]), int(body_lines[1])
    return {
        "name": name,
        "kind": "CONSTRUCTOR" if is_constructor else "METHOD",
        "is_constructor": is_constructor,
        "modifiers": list(modifiers),
        "annotations": list(annotations),
        "is_static": "static" in modifiers,
        "is_abstract": "abstract" in modifiers,
        "is_varargs": any(parameter_type.endswith("...") for parameter_type in parameter_types),
        "return_type": return_type,
        "parameters": parameters,
        "parameter_types": list(parameter_types),
        "signature": f"{name}({types_only})",
        "full_signature": f"{modifier_prefix}{return_type_text}{name}({with_names})".strip(),
        "full_signature_parameters": f"{modifier_prefix}{return_type_text}{name}({types_only})".strip(),
        "body_present": bool(body_lines),
        "body_start_line": start_line,
        "body_end_line": end_line,
        "body_sha1": body_sha1,
        "invocations": list(invocations or []),
        "field_accesses": [],
        "method_references": [],
        "instantiated_types": [],
        "local_variables": [],
    }


def make_type(
    qualified_name: str,
    simple_name: Optional[str] = None,
    kind: str = "CLASS",
    modifiers: Sequence[str] = ("public",),
    superclass: Optional[Dict[str, Any]] = None,
    interfaces: Sequence[Dict[str, Any]] = (),
    signature: str = "",
    fields: Sequence[Dict[str, Any]] = (),
    constructors: Sequence[Dict[str, Any]] = (),
    methods: Sequence[Dict[str, Any]] = (),
    declaration_order: int = 0,
    is_nested: bool = False,
    enclosing_type: Optional[str] = None,
    start_line: int = 1,
    end_line: int = 10,
    subtypes: Sequence[str] = (),
) -> Dict[str, Any]:
    """Build a ``TypeEntry``."""
    return {
        "qualified_name": qualified_name,
        "simple_name": simple_name if simple_name is not None else qualified_name.split(".")[-1],
        "kind": kind,
        "declaration_order": declaration_order,
        "is_nested": is_nested,
        "is_inner": is_nested and kind == "CLASS",
        "enclosing_type": enclosing_type,
        "modifiers": list(modifiers),
        "type_parameters": [],
        "superclass": superclass,
        "interfaces": list(interfaces),
        "signature": signature,
        "source_start_line": start_line,
        "source_end_line": end_line,
        "subtypes_in_project": list(subtypes),
        "supertypes_in_project": [],
        "fields": list(fields),
        "constructors": list(constructors),
        "methods": list(methods),
    }


def make_file(path: str, types: Sequence[Dict[str, Any]] = (), package: str = "", status: str = "OK") -> Dict[str, Any]:
    """Build a ``FileEntry``."""
    return {
        "path": path,
        "package": package,
        "parse_status": status,
        "declared_type_count": len(types),
        "top_level_types": [
            type_entry["qualified_name"]
            for type_entry in types
            if not type_entry.get("is_nested")
        ],
        "types": list(types),
    }


def make_spoon_document(
    files: Optional[Sequence[Dict[str, Any]]] = None,
    diagnostics: Optional[Sequence[Dict[str, Any]]] = None,
    schema_version: str = SCHEMA_VERSION,
) -> Dict[str, Any]:
    """Build a complete, schema-valid Spoon document."""
    file_list = list(files or [])
    types = sum(len(file_entry.get("types") or []) for file_entry in file_list)
    invocations = [
        invocation
        for file_entry in file_list
        for type_entry in file_entry.get("types") or []
        for method in (type_entry.get("methods") or []) + (type_entry.get("constructors") or [])
        for invocation in method.get("invocations") or []
    ]
    resolved = sum(1 for invocation in invocations if invocation.get("declaring_type"))
    document = {
        "schema_version": schema_version,
        "generator": {
            "name": "spoon-analyzer",
            "version": "1.0.0",
            "spoon_version": "11.5.0",
        },
        "environment": {
            "runtime_java_version": 17,
            "runtime_java_version_string": "17.0.9",
            "runtime_java_vendor": "test",
            "compliance_level_requested": "auto",
            "compliance_level_effective": 11,
            "compliance_level_source": "test",
            "compliance_level_evidence": "test",
            "compliance_candidates": [11, 21],
            "no_classpath": True,
            "ignore_syntax_errors": False,
            "encoding": "UTF-8",
            "spoon_version": "11.5.0",
            "attempts": [],
        },
        "repo": {"root": ".", "project_name": "fixture", "files_scanned": len(file_list)},
        "stats": {
            "files_scanned": len(file_list),
            "files_parsed": len(file_list),
            "files_dropped": 0,
            "files_skipped_too_large": 0,
            "files_truncated_by_limit": 0,
            "types": types,
            "methods": sum(
                len(type_entry.get("methods") or [])
                for file_entry in file_list
                for type_entry in file_entry.get("types") or []
            ),
            "constructors": sum(
                len(type_entry.get("constructors") or [])
                for file_entry in file_list
                for type_entry in file_entry.get("types") or []
            ),
            "invocations_total": len(invocations),
            "invocations_resolved": resolved,
            "invocations_unresolved": len(invocations) - resolved,
            "types_unresolved": 0,
        },
        "diagnostics": list(diagnostics or []),
        "files": file_list,
        "index": {"types_by_qualified_name": {}, "subtypes_by_supertype": {}},
    }
    return document


# ---------------------------------------------------------------------------
# FocalContext-like document used by the adapter tests
# ---------------------------------------------------------------------------
def focal_context_document() -> Dict[str, Any]:
    """A document that mirrors ``tests/fixtures/java/sample_java_repo``.

    The literal strings (``public class FocalContext extends Parent implements
    IAction, Clonable``) are the same ones pinned by ``U-AST-02`` so the adapter
    parity tests compare real contracts, not invented ones.
    """
    external_invocation = make_invocation(
        "getSomeStrFromSamePackExt01",
        declaring_type="com.eljavatar.focals.SamePackageExternal01",
        resolved_signature="getSomeStrFromSamePackExt01()",
        resolution="PROJECT",
        confidence="EXACT",
        target_type=make_type_ref("com.eljavatar.focals.SamePackageExternal01"),
        line=32,
        column=20,
    )
    internal_invocation = make_invocation(
        "helper",
        argument_types=["int"],
        declaring_type="com.eljavatar.focals.FocalContext",
        resolved_signature="helper(int)",
        resolution="INTERNAL",
        confidence="EXACT",
        line=31,
        column=26,
    )
    unresolved_invocation = make_invocation(
        "missingMethod",
        argument_types=["unknownType"],
        resolution="UNRESOLVED",
        confidence="UNKNOWN",
        line=33,
        column=9,
    )

    do_something = make_method(
        "doSomething",
        parameter_types=[
            "Map.Entry<String,@NullableString>",
            "List<ExternalContext01>",
            "ExternalContext01",
            "Map.Entry<String,ExternalContext01>",
            "Object[]",
        ],
        parameter_names=["entry", "listExt", "ext_01", "entry01", "arrays"],
        modifiers=["public"],
        return_type=make_type_ref("java.lang.String", "String", resolved=True),
        invocations=[internal_invocation, external_invocation, unresolved_invocation],
        body_lines=[28, 35],
        body_sha1="deadbeef",
    )
    run_some_void = make_method(
        "runSomeVoid",
        parameter_types=["String"],
        parameter_names=["val"],
        modifiers=["private"],
        return_type=make_type_ref("void", "void", resolved=True),
        body_lines=[83, 85],
    )
    constructor = make_method(
        "FocalContext",
        parameter_types=[],
        modifiers=["public"],
        is_constructor=True,
        body_lines=[20, 22],
    )

    focal_context = make_type(
        "com.eljavatar.focals.FocalContext",
        "FocalContext",
        modifiers=["public"],
        superclass=make_type_ref("com.eljavatar.focals.Parent", "Parent"),
        interfaces=[
            make_type_ref("com.eljavatar.focals.IAction", "IAction"),
            make_type_ref("java.lang.Cloneable", "Clonable", resolved=True),
        ],
        signature="public class FocalContext extends Parent implements IAction, Clonable",
        fields=[
            {
                "name": "ext01",
                "type": "ExternalContext01",
                "type_resolved": False,
                "modifiers": ["private"],
                "is_static": False,
                "original_string": "private ExternalContext01 ext01;",
            },
            {
                "name": "fromSamePackExt01",
                "type": "SamePackageExternal01",
                "type_resolved": False,
                "modifiers": ["private"],
                "is_static": False,
                "original_string": "private SamePackageExternal01 fromSamePackExt01;",
            },
        ],
        constructors=[constructor],
        methods=[do_something, run_some_void],
        start_line=14,
        end_line=120,
    )
    nested = make_type(
        "com.eljavatar.focals.FocalContext$Inner",
        "Inner",
        modifiers=["private"],
        is_nested=True,
        enclosing_type="com.eljavatar.focals.FocalContext",
        declaration_order=1,
        start_line=100,
        end_line=110,
    )
    file_entry = make_file(
        "src/main/com/eljavatar/focals/FocalContext.java",
        [focal_context, nested],
        package="com.eljavatar.focals",
    )
    document = make_spoon_document([file_entry])
    document["index"]["types_by_qualified_name"] = {
        "com.eljavatar.focals.FocalContext": {
            "file": file_entry["path"],
            "type_order": 0,
        }
    }
    document["index"]["subtypes_by_supertype"] = {"com.eljavatar.focals.Parent": ["com.eljavatar.focals.FocalContext"]}
    return copy.deepcopy(document)


# ---------------------------------------------------------------------------
# Misc helpers
# ---------------------------------------------------------------------------
def write_json(path: Path, payload: Dict[str, Any]) -> Path:
    """Write a JSON payload to ``path`` and return the path."""
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload), encoding="utf-8")
    return path


def collect_invocations(document: Dict[str, Any]) -> List[Dict[str, Any]]:
    """Flatten every invocation of every type/method in the document."""
    invocations: List[Dict[str, Any]] = []
    for file_entry in document.get("files") or []:
        for type_entry in file_entry.get("types") or []:
            for method in (type_entry.get("constructors") or []) + (type_entry.get("methods") or []):
                invocations.extend(method.get("invocations") or [])
    return invocations


def method_names(type_entry: Dict[str, Any]) -> Iterable[str]:
    """Names of the methods and constructors declared by a type entry."""
    for method in (type_entry.get("constructors") or []) + (type_entry.get("methods") or []):
        yield str(method.get("name"))
