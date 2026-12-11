"""Adaptadores entre el documento de Spoon y el esquema del pipeline.

El contrato de la etapa 1 (``ClassParser`` + ``DependencyParserUtils``) es la
fuente de verdad del dataset. Este modulo **nunca** lo sustituye: traduce el JSON
de Spoon a las mismas estructuras y ofrece utilidades para enriquecer metodos
focales con una clave namespaced (``spoon_context``).

Reglas de diseno:

* Logica pura sobre ``dict``/``list``: no importa ``tree_sitter``, de modo que las
  pruebas unitarias corran sin el parser.
* ``merge_focal_context()`` es **aditivo**: copia el diccionario y anade
  ``spoon_context`` sin reemplazar ni eliminar ninguna clave existente.
* Las funciones toleran documentos incompletos: usan ``.get`` y devuelven
  valores neutros en lugar de lanzar ``KeyError``.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

#: Equivalencias entre primitivos y wrappers, espejo de
#: ``dependency_parser_utils.JAVA_LANG_TYPES_MAPPER`` (no se importa el modulo
#: original para no arrastrar ``tree_sitter`` a las pruebas de los adaptadores).
WRAPPER_EQUIVALENTS: Dict[str, str] = {
    "Boolean": "boolean",
    "boolean": "Boolean",
    "Byte": "byte",
    "byte": "Byte",
    "Character": "char",
    "char": "Character",
    "Double": "double",
    "double": "Double",
    "Float": "float",
    "float": "Float",
    "Integer": "int",
    "int": "Integer",
    "Long": "long",
    "long": "Long",
    "Short": "short",
    "short": "Short",
}

#: Claves que produce ``ClassParser.get_class_metadata`` por clase.
CLASS_METADATA_KEYS: Tuple[str, ...] = (
    "class_name",
    "superclass",
    "interfaces",
    "class_signature",
    "class_modifier",
    "has_constructor",
    "fields",
    "argument_list",
    "methods",
    "imports",
    "package",
)

#: Claves que produce ``ClassParser.get_function_metadata`` por metodo.
METHOD_METADATA_KEYS: Tuple[str, ...] = (
    "method_name",
    "parameters",
    "parameters_list",
    "modifiers",
    "type_parameters",
    "return",
    "body",
    "class",
    "signature",
    "full_signature",
    "full_signature_parameters",
    "class_method_signature",
    "is_testcase",
    "test_use_mockito",
    "is_constructor",
    "is_get_or_set",
    "use_some_field",
    "class_fields_used",
    "class_methods_used",
    "class_method_references_used",
    "var_declars",
    "used_external_dependencies",
    "methods_from_external_dependencies",
    "method_references_from_external_dependencies",
    "fields_from_external_dependencies",
    "method_dependencies_by_class",
    "method_references_dependencies_by_class",
    "field_dependencies_by_class",
    "undefined_method_dependencies",
    "class_methods_that_invoke_other_methods",
)


# ---------------------------------------------------------------------------
# Indice del documento
# ---------------------------------------------------------------------------
@dataclass
class SpoonIndex:
    """Vistas indexadas del documento de Spoon.

    ``types`` usa el nombre calificado como clave y agrega ``_file`` y
    ``_declaration_order`` a cada entrada para no perder el contexto de archivo.
    """

    document: Dict[str, Any]
    by_file: Dict[str, Dict[str, Any]] = field(default_factory=dict)
    types: Dict[str, Dict[str, Any]] = field(default_factory=dict)
    by_simple_name: Dict[str, List[str]] = field(default_factory=dict)
    subtypes: Dict[str, List[str]] = field(default_factory=dict)

    @property
    def environment(self) -> Dict[str, Any]:
        """Bloque ``environment`` del documento."""
        return self.document.get("environment") or {}

    @property
    def stats(self) -> Dict[str, Any]:
        """Bloque ``stats`` del documento."""
        return self.document.get("stats") or {}


def build_type_index(document: Dict[str, Any]) -> SpoonIndex:
    """Construye el indice de tipos a partir del documento de Spoon."""
    index = SpoonIndex(document=document)
    for file_entry in document.get("files") or []:
        path = str(file_entry.get("path") or "")
        index.by_file[path] = file_entry
        for type_entry in file_entry.get("types") or []:
            qualified = str(type_entry.get("qualified_name") or "")
            if not qualified:
                continue
            # 1) Se agrega el contexto de archivo sin mutar el documento original.
            enriched = dict(type_entry)
            enriched["_file"] = path
            enriched["_declaration_order"] = type_entry.get("declaration_order", 0)
            enriched["_package"] = file_entry.get("package") or ""
            index.types[qualified] = enriched
            simple = str(type_entry.get("simple_name") or "")
            if simple:
                index.by_simple_name.setdefault(simple, []).append(qualified)
    index.subtypes = dict((document.get("index") or {}).get("subtypes_by_supertype") or {})
    return index


def iter_types(index: SpoonIndex) -> Iterable[Dict[str, Any]]:
    """Itera los tipos en orden de archivo y de declaracion."""
    for path in sorted(index.by_file):
        for type_entry in index.by_file[path].get("types") or []:
            qualified = str(type_entry.get("qualified_name") or "")
            if qualified in index.types:
                yield index.types[qualified]


def find_type(index: SpoonIndex, name: str) -> Optional[Dict[str, Any]]:
    """Busca un tipo por nombre calificado o, si es inequivoco, por nombre simple."""
    if not name:
        return None
    if name in index.types:
        return index.types[name]
    candidates = index.by_simple_name.get(name, [])
    if len(candidates) == 1:
        return index.types.get(candidates[0])
    return None


# ---------------------------------------------------------------------------
# Traduccion a las estructuras de ClassParser
# ---------------------------------------------------------------------------
def _join_modifiers(modifiers: Optional[Sequence[str]]) -> str:
    """Une modificadores en el orden recibido."""
    return " ".join(modifiers or [])


def _extends_text(type_entry: Dict[str, Any]) -> str:
    """Texto ``extends X`` con el nombre simple, vacio si no aplica."""
    superclass = type_entry.get("superclass")
    if not superclass or superclass.get("implicit"):
        return ""
    return f"extends {superclass.get('simple_name')}"


def _implements_text(type_entry: Dict[str, Any]) -> str:
    """Texto ``implements A, B`` (o ``extends`` para interfaces)."""
    interfaces = type_entry.get("interfaces") or []
    if not interfaces:
        return ""
    keyword = "extends" if type_entry.get("kind") == "INTERFACE" else "implements"
    return f"{keyword} " + ", ".join(str(item.get("simple_name")) for item in interfaces)


def _argument_list(type_entry: Dict[str, Any]) -> str:
    """Texto de los parametros de tipo, por ejemplo ``<T, U>``."""
    parameters = type_entry.get("type_parameters") or []
    return f"<{', '.join(parameters)}>" if parameters else ""


def _field_to_class_parser(field_entry: Dict[str, Any]) -> Dict[str, Any]:
    """Traduce un campo de Spoon a la forma de ``ClassParser.get_class_fields``."""
    return {
        "original_string": field_entry.get("original_string") or "",
        "modifier": _join_modifiers(field_entry.get("modifiers")),
        # Spoon no emite anotaciones por campo en este contrato: se mantiene la clave.
        "field_use_mockito_annotations": False,
        "type": field_entry.get("type") or "",
        "declarator": field_entry.get("name") or "",
        "var_name": field_entry.get("name") or "",
    }


def to_class_parser_metadata(index: SpoonIndex, type_entry: Dict[str, Any]) -> Dict[str, Any]:
    """Convierte un tipo de Spoon al diccionario de clase de ``ClassParser``.

    El conjunto de claves coincide exactamente con
    ``ClassParser.parse_file()`` (ver ``CLASS_METADATA_KEYS``); ``imports`` se
    deja vacio porque el contrato de Spoon no los emite y la autoridad sigue
    siendo tree-sitter.
    """
    owner_qualified = str(type_entry.get("qualified_name") or "")
    package_name = str(type_entry.get("_package") or "")
    metadata: Dict[str, Any] = {
        "class_name": type_entry.get("simple_name") or "",
        "superclass": _extends_text(type_entry),
        "interfaces": _implements_text(type_entry),
        "class_signature": type_entry.get("signature") or "",
        "class_modifier": _join_modifiers(type_entry.get("modifiers")),
        "has_constructor": bool(type_entry.get("constructors")),
        "fields": [_field_to_class_parser(item) for item in type_entry.get("fields") or []],
        "argument_list": _argument_list(type_entry),
        "methods": [
            spoon_method_to_metadata(index, method, owner_qualified)
            for method in (type_entry.get("constructors") or []) + (type_entry.get("methods") or [])
        ],
        "imports": [],
        "package": f"package {package_name};" if package_name else "",
    }
    return metadata


def spoon_method_to_metadata(
    index: SpoonIndex, method_entry: Dict[str, Any], owner_qualified: str
) -> Dict[str, Any]:
    """Traduce un metodo o constructor de Spoon a la forma de ``ClassParser``."""
    name = str(method_entry.get("name") or "")
    parameter_types = list(method_entry.get("parameter_types") or [])
    parameters = list(method_entry.get("parameters") or [])
    with_names = " ".join(
        f"{item.get('type')} {item.get('name')}" for item in parameters
    )
    return_type = method_entry.get("return_type") or {}
    dependencies = group_dependencies_by_class(method_entry)
    undefined = sorted(
        {
            str(item.get("name"))
            for item in method_entry.get("invocations") or []
            if item.get("resolution") == "UNRESOLVED"
        }
    )
    external_types = sorted(
        {
            str(item.get("declaring_type"))
            for item in method_entry.get("invocations") or []
            if item.get("declaring_type") and item.get("resolution") in {"EXTERNAL", "PROJECT"}
        }
    )
    return {
        "method_name": name,
        "parameters": f"{name}({', '.join(parameter_types)})",
        "parameters_list": parameter_types,
        "modifiers": _join_modifiers(method_entry.get("modifiers")),
        "type_parameters": "",
        "return": str(return_type.get("simple_name") or ""),
        "body": None,
        "class": None,
        "signature": method_entry.get("signature") or "",
        "full_signature": method_entry.get("full_signature") or "",
        "full_signature_parameters": method_entry.get("full_signature_parameters") or "",
        "class_method_signature": f"{owner_qualified.split('.')[-1]}.{name}({with_names})",
        "is_testcase": "Test" in (method_entry.get("annotations") or []),
        "test_use_mockito": False,
        "is_constructor": bool(method_entry.get("is_constructor")),
        "is_get_or_set": False,
        "use_some_field": bool(method_entry.get("field_accesses")),
        "class_fields_used": [item.get("name") for item in method_entry.get("field_accesses") or []],
        "class_methods_used": [
            str(item.get("name"))
            for item in method_entry.get("invocations") or []
            if item.get("resolution") == "INTERNAL"
        ],
        "class_method_references_used": [
            str(item.get("name")) for item in method_entry.get("method_references") or []
        ],
        "var_declars": {
            str(item.get("name")): str(item.get("type"))
            for item in method_entry.get("local_variables") or []
        },
        "used_external_dependencies": external_types,
        "methods_from_external_dependencies": sorted(
            str(item.get("resolved_signature"))
            for item in method_entry.get("invocations") or []
            if item.get("resolved_signature") and item.get("resolution") in {"EXTERNAL", "PROJECT"}
        ),
        "method_references_from_external_dependencies": sorted(
            str(item.get("name")) for item in method_entry.get("method_references") or []
        ),
        "fields_from_external_dependencies": [],
        "method_dependencies_by_class": dependencies,
        "method_references_dependencies_by_class": {},
        "field_dependencies_by_class": {},
        "undefined_method_dependencies": undefined,
        "class_methods_that_invoke_other_methods": {},
    }


# ---------------------------------------------------------------------------
# Contexto dinamico
# ---------------------------------------------------------------------------
def group_dependencies_by_class(method_entry: Dict[str, Any]) -> Dict[str, Dict[str, Any]]:
    """Agrupa invocaciones por tipo declarante, en la forma de ``method_dependencies_by_class``.

    Se excluyen las invocaciones ``INTERNAL`` (la propia clase focal) y las no
    resueltas: el consumidor las recibe por separado.
    """
    grouped: Dict[str, Dict[str, Any]] = {}
    for invocation in method_entry.get("invocations") or []:
        declaring = invocation.get("declaring_type")
        resolution = invocation.get("resolution")
        if not declaring or resolution not in {"PROJECT", "EXTERNAL"}:
            continue
        signature = str(invocation.get("resolved_signature") or invocation.get("name"))
        grouped.setdefault(str(declaring), {})[signature] = {
            "method_name": invocation.get("name"),
            "parameters_list": list(invocation.get("argument_types") or []),
        }
    return grouped


def build_spoon_context(
    index: SpoonIndex, type_entry: Dict[str, Any], method_entry: Dict[str, Any]
) -> Dict[str, Any]:
    """Construye el bloque ``spoon_context`` de un metodo focal candidato."""
    invocations = list(method_entry.get("invocations") or [])
    summary = {
        "total": len(invocations),
        "internal": sum(1 for item in invocations if item.get("resolution") == "INTERNAL"),
        "project": sum(1 for item in invocations if item.get("resolution") == "PROJECT"),
        "external": sum(1 for item in invocations if item.get("resolution") == "EXTERNAL"),
        "unresolved": sum(1 for item in invocations if item.get("resolution") == "UNRESOLVED"),
    }
    return {
        "schema_version": str((index.document or {}).get("schema_version") or ""),
        "declaring_type": type_entry.get("qualified_name"),
        "file": type_entry.get("_file"),
        "signature": method_entry.get("signature"),
        "full_signature": method_entry.get("full_signature"),
        "body_start_line": method_entry.get("body_start_line"),
        "body_end_line": method_entry.get("body_end_line"),
        "body_sha1": method_entry.get("body_sha1"),
        "body_present": bool(method_entry.get("body_present")),
        "invocations": invocations,
        "dependencies_by_class": group_dependencies_by_class(method_entry),
        "unresolved_invocations": [
            str(item.get("name")) for item in invocations if item.get("resolution") == "UNRESOLVED"
        ],
        "summary": summary,
    }


def merge_focal_context(
    tree_sitter_method: Dict[str, Any], spoon_context: Optional[Dict[str, Any]]
) -> Dict[str, Any]:
    """Devuelve una copia del metodo con ``spoon_context`` agregado.

    Es estrictamente aditivo: ninguna clave existente se modifica ni se elimina.
    Si ``spoon_context`` es ``None`` se devuelve una copia equivalente al original.
    """
    merged = dict(tree_sitter_method)
    if spoon_context:
        merged["spoon_context"] = spoon_context
    return merged


# ---------------------------------------------------------------------------
# Resolucion de sobrecargas
# ---------------------------------------------------------------------------
def split_top_level(text: str, separator: str = ",") -> List[str]:
    """Divide ``text`` por ``separator`` ignorando los separadores anidados en ``<>``/``[]``."""
    parts: List[str] = []
    depth_angle = 0
    depth_square = 0
    depth_paren = 0
    current: List[str] = []
    for character in text:
        if character == "<":
            depth_angle += 1
        elif character == ">":
            depth_angle = max(0, depth_angle - 1)
        elif character == "[":
            depth_square += 1
        elif character == "]":
            depth_square = max(0, depth_square - 1)
        elif character == "(":
            depth_paren += 1
        elif character == ")":
            depth_paren = max(0, depth_paren - 1)
        if (
            character == separator
            and depth_angle == 0
            and depth_square == 0
            and depth_paren == 0
        ):
            parts.append("".join(current).strip())
            current = []
            continue
        current.append(character)
    if current:
        parts.append("".join(current).strip())
    return parts


def parse_signature(signature: str) -> Tuple[str, List[str]]:
    """Parsea ``nombre(tipos)`` y devuelve ``(nombre, tipos)``.

    Si la firma no tiene parentesis se devuelve ``(signature, [])``.
    """
    if not signature or "(" not in signature:
        return (signature or "").strip(), []
    name, _, rest = signature.partition("(")
    arguments = rest.rsplit(")", 1)[0]
    types = [item for item in split_top_level(arguments) if item]
    return name.strip(), types


def _type_matches(expected: str, actual: str) -> int:
    """Puntua la afinidad entre el tipo esperado y el tipo real del argumento.

    ``2`` coincidencia exacta, ``1`` coincidencia por wrapper o por tipo base de
    array/generico, ``0`` sin coincidencia.
    """
    left = (expected or "").strip()
    right = (actual or "").strip()
    if not left or not right:
        return 0
    if left == right:
        return 2
    if right == "unknownType":
        return 1
    if left.split("<")[0] == right.split("<")[0]:
        return 1
    if left.split("[")[0] == right.split("[")[0]:
        return 1
    if WRAPPER_EQUIVALENTS.get(left) == right or WRAPPER_EQUIVALENTS.get(right) == left:
        return 1
    return 0


def resolve_overload(
    focal_methods: Sequence[Dict[str, Any]], invoked_signature: str
) -> Optional[Dict[str, Any]]:
    """Resuelve la sobrecarga invocada por aridad y tipo.

    Devuelve el candidato unico o ``None`` si no hay candidatos o si la
    puntuacion empata (ambiguedad). Es la pieza que, activada por
    ``--spoon_resolve_overloads``, convertiria la ``xfail`` U-MAP-07 en verde.
    """
    name, argument_types = parse_signature(invoked_signature)
    candidates = [
        method
        for method in focal_methods
        if _method_name(method) == name
        and len(_parameter_types(method)) == len(argument_types)
    ]
    if not candidates:
        return None
    if len(candidates) == 1:
        return candidates[0]

    scored: List[Tuple[int, Dict[str, Any]]] = []
    for candidate in candidates:
        expected = _parameter_types(candidate)
        score = sum(_type_matches(left, right) for left, right in zip(expected, argument_types))
        scored.append((score, candidate))

    scored.sort(key=lambda item: item[0], reverse=True)
    best_score = scored[0][0]
    best = [candidate for score, candidate in scored if score == best_score]
    if len(best) != 1 or best_score == 0:
        # 1) Empate o ningun tipo compatible: no se arriesga una resolucion erronea.
        return None
    return best[0]


def _method_name(method: Dict[str, Any]) -> str:
    """Nombre del metodo segun el esquema de Spoon (``name``) o el de ClassParser."""
    value = method.get("name")
    if value is None:
        value = method.get("method_name")
    return str(value or "")


def _parameter_types(method: Dict[str, Any]) -> List[str]:
    """Tipos de parametro de un metodo, vengan de Spoon o del esquema de ClassParser.

    El JSON de ``spoon-analyzer`` usa ``parameter_types``; ``to_class_parser_metadata``
    produce ``parameters_list``. La resolucion de sobrecargas debe servir para ambos.
    """
    types = method.get("parameter_types")
    if types is None:
        types = method.get("parameters_list")
    return [str(item) for item in (types or [])]


# ---------------------------------------------------------------------------
# Utilidades de diagnostico
# ---------------------------------------------------------------------------
def compare_types(
    index: SpoonIndex, tree_sitter_class: Dict[str, Any]
) -> Dict[str, Any]:
    """Compara la vision de tree-sitter y la de Spoon para un tipo (modo ``verify``)."""
    name = tree_sitter_class.get("class_name")
    spoon_type = find_type(index, str(name)) if name else None
    if spoon_type is None:
        return {"class_name": name, "found_in_spoon": False}
    spoon_metadata = to_class_parser_metadata(index, spoon_type)
    tree_sitter_methods = {
        method.get("method_name") for method in tree_sitter_class.get("methods") or []
    }
    spoon_methods = {method.get("method_name") for method in spoon_metadata.get("methods") or []}
    return {
        "class_name": name,
        "found_in_spoon": True,
        "signature_equal": tree_sitter_class.get("class_signature")
        == spoon_metadata.get("class_signature"),
        "tree_sitter_only_methods": sorted(tree_sitter_methods - spoon_methods),
        "spoon_only_methods": sorted(spoon_methods - tree_sitter_methods),
        "field_count": {
            "tree_sitter": len(tree_sitter_class.get("fields") or []),
            "spoon": len(spoon_metadata.get("fields") or []),
        },
    }


def extract_regex_group(pattern: str, text: str) -> Optional[str]:
    """Primer grupo de ``pattern`` en ``text``, o ``None`` (util en pruebas)."""
    match = re.search(pattern, text)
    return match.group(1) if match else None
