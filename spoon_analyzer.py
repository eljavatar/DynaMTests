"""Cliente Python del analizador Spoon.

Este modulo es el unico punto desde el que la etapa 1 habla con el JAR de
Spoon. Concentra cuatro responsabilidades que no deben filtrarse al pipeline:

1. **Resolucion del binario**: flag, variable de entorno o ``tools/spoon/``.
2. **Cache por repositorio**: clave ``repo_id`` + huella del contenido, escritura
   atomica y validacion de esquema al leer.
3. **Timeouts y errores**: ``analyze_repo_safely()`` nunca lanza; devuelve un
   :class:`SpoonResult` con estado explicito para que el minado continue.
4. **Validacion del contrato**: rechaza documentos con ``schema_version``
   incompatible o invariantes rotas antes de exponerlos al pipeline.

El modulo no importa ``tree_sitter`` ni ``pandas``: solo bibliotecas estandar, de
modo que la bateria de pruebas pueda ejercitarlo en cualquier entorno.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

#: Raiz del proyecto (el modulo vive en el root del repositorio).
REPO_ROOT = Path(__file__).resolve().parent

#: Patron de busqueda del JAR dentro de ``tools/spoon``.
DEFAULT_JAR_GLOB = "tools/spoon/spoon-analyzer-*-shaded.jar"

#: Variable de entorno para apuntar a un JAR alternativo.
JAR_ENV_VAR = "DYNAMTESTS_SPOON_JAR"

#: Variable de entorno para mover la raiz de cache.
CACHE_ENV_VAR = "DYNAMTESTS_SPOON_CACHE"

#: Timeout por defecto de una ejecucion del JAR, en segundos.
DEFAULT_TIMEOUT_S = 1800

#: Version de esquema aceptada (major).
SUPPORTED_SCHEMA_MAJOR = "1"

#: Estados posibles de un :class:`SpoonResult`.
STATUS_OK = "ok"
STATUS_DISABLED = "disabled"
STATUS_UNAVAILABLE = "unavailable"
STATUS_TIMEOUT = "timeout"
STATUS_ERROR = "error"
STATUS_SCHEMA_MISMATCH = "schema_mismatch"

#: Interpretacion de los codigos de salida del JAR.
EXIT_CODE_SEMANTICS = {
    0: "ok",
    2: "usage",
    3: "jdk_too_old",
    4: "bad_project",
    5: "no_java_files",
    6: "model_build_failed",
    7: "io_error",
    8: "internal",
}

#: Directorios que nunca se consideran parte del codigo fuente del repositorio.
_EXCLUDED_DIRS = {"src/test", "target", "build", ".git", ".gradle", "node_modules"}

#: Cache de disponibilidad (jar, java) -> (bool, motivo).
_AVAILABILITY_CACHE: Dict[Tuple[str, str], Tuple[bool, str]] = {}


# ---------------------------------------------------------------------------
# Errores
# ---------------------------------------------------------------------------
class SpoonError(RuntimeError):
    """Error base del cliente de Spoon."""


class SpoonTimeoutError(SpoonError):
    """El JAR excedio el timeout configurado."""


class SpoonExecutionError(SpoonError):
    """El JAR termino con un codigo de salida distinto de cero."""

    def __init__(self, exit_code: int, stderr_tail: str, message: str = "") -> None:
        self.exit_code = exit_code
        self.stderr_tail = stderr_tail
        super().__init__(message or f"spoon-analyzer exited with code {exit_code}")


class SpoonSchemaError(SpoonError):
    """El documento devuelto no cumple el contrato JSON."""


# ---------------------------------------------------------------------------
# Configuracion y resultados
# ---------------------------------------------------------------------------
@dataclass(frozen=True)
class SpoonConfig:
    """Configuracion inmutable de una ejecucion del analizador.

    Los valores por defecto reproducen el comportamiento actual del pipeline:
    Spoon deshabilitado y, cuando se habilita, sin classpath y con cascada de
    compliance.
    """

    enabled: bool = False
    mode: str = "enrich"
    jar_path: Optional[str] = None
    java_bin: Optional[str] = None
    timeout_s: int = DEFAULT_TIMEOUT_S
    compliance: str = "auto"
    cache_dir: Optional[str] = None
    jvm_args: Tuple[str, ...] = ("-Xmx2g", "-Dfile.encoding=UTF-8")
    encoding: str = "auto"
    max_files: int = 40000
    max_file_size_mb: int = 4


@dataclass(frozen=True)
class Fingerprint:
    """Huella del contenido de un repositorio.

    ``strategy`` documenta como se calculo: ``git_head`` (exacta y barata en
    clones), ``content_hash`` (exacta pero costosa) o ``metadata_hash``
    (aproximada, solo para repositorios gigantes).
    """

    value: str
    strategy: str


@dataclass
class SpoonResult:
    """Resultado de ``analyze_repo_safely()``. Nunca es una excepcion."""

    status: str
    data: Optional[Dict[str, Any]] = None
    diagnostics: List[Dict[str, Any]] = field(default_factory=list)
    duration_ms: int = 0
    fingerprint: Optional[str] = None
    fingerprint_strategy: Optional[str] = None
    cached: bool = False
    exit_code: Optional[int] = None
    error_detail: Optional[str] = None
    jar_path: Optional[str] = None
    mode: str = "enrich"

    @property
    def ok(self) -> bool:
        """Indica si hay documento utilizable por los adaptadores."""
        return self.status == STATUS_OK and isinstance(self.data, dict)


# ---------------------------------------------------------------------------
# Resolucion de binarios
# ---------------------------------------------------------------------------
def _version_key(path: Path) -> Tuple[int, ...]:
    """Extrae los numeros de version del nombre del JAR para ordenar candidatos."""
    numbers = re.findall(r"\d+", path.name)
    return tuple(int(number) for number in numbers) if numbers else (0,)


def resolve_jar(config: SpoonConfig, repo_root: Optional[os.PathLike] = None) -> Optional[Path]:
    """Resuelve el JAR segun la precedencia flag -> entorno -> ``tools/spoon``.

    Devuelve ``None`` cuando no existe ningun candidato, nunca lanza.
    """
    # 1) El flag explicito gana: permite fijar una version para un experimento.
    if config.jar_path:
        candidate = Path(config.jar_path)
        return candidate if candidate.is_file() else None

    # 2) La variable de entorno permite cambiar de JAR sin tocar el codigo.
    env_value = os.environ.get(JAR_ENV_VAR)
    if env_value:
        candidate = Path(env_value)
        if candidate.is_file():
            return candidate

    # 3) Distribucion por defecto: el JAR de mayor version en tools/spoon.
    root = Path(repo_root) if repo_root is not None else REPO_ROOT
    try:
        candidates = sorted(root.glob(DEFAULT_JAR_GLOB), key=_version_key, reverse=True)
    except OSError:
        return None
    return candidates[0] if candidates else None


def java_executable(config: SpoonConfig) -> str:
    """Resuelve el ejecutable de Java: flag -> ``JAVA_HOME`` -> ``java`` del PATH."""
    if config.java_bin:
        return config.java_bin

    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        binary = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if binary.is_file():
            return str(binary)
    return "java"


def _run_quiet(args: Sequence[str], timeout: float = 20.0) -> Tuple[int, str]:
    """Ejecuta un comando corto y devuelve ``(codigo, salida_combinada)``."""
    try:
        completed = subprocess.run(
            list(args),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=timeout,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return -1, ""
    output = completed.stdout.decode("utf-8", errors="replace") if completed.stdout else ""
    return completed.returncode, output


def java_feature_version(java_bin: str) -> Optional[int]:
    """Devuelve la version mayor del JDK o ``None`` si no se puede determinar."""
    code, output = _run_quiet([java_bin, "-version"])
    if code != 0:
        return None
    # ``java -version`` escribe en stderr, que se redirige a stdout en _run_quiet.
    match = re.search(r'version\s+"?(\d+)(?:\.(\d+))?', output)
    if not match:
        return None
    major = int(match.group(1))
    if major == 1 and match.group(2):
        major = int(match.group(2))
    return major


def is_available(config: SpoonConfig, repo_root: Optional[os.PathLike] = None) -> bool:
    """Indica si hay JAR y JDK 17+ para ejecutar el analizador."""
    return describe_availability(config, repo_root)[0]


def describe_availability(
    config: SpoonConfig, repo_root: Optional[os.PathLike] = None
) -> Tuple[bool, str]:
    """Devuelve ``(disponible, motivo)``; el motivo se escribe en el log de etapa 1."""
    jar = resolve_jar(config, repo_root)
    java_bin = java_executable(config)
    key = (str(jar) if jar else "", java_bin)
    cached = _AVAILABILITY_CACHE.get(key)
    if cached is not None:
        return cached

    if jar is None:
        result = (False, f"Spoon JAR not found (looked for {DEFAULT_JAR_GLOB})")
    else:
        feature = java_feature_version(java_bin)
        if feature is None:
            result = (False, f"java executable not usable: {java_bin}")
        elif feature < 17:
            result = (False, f"Spoon 11.x requires JDK 17+, found JDK {feature}")
        else:
            result = (True, f"jar={jar.name} java={feature}")
    _AVAILABILITY_CACHE[key] = result
    return result


def clear_availability_cache() -> None:
    """Limpia la cache de disponibilidad (usado por las pruebas)."""
    _AVAILABILITY_CACHE.clear()


# ---------------------------------------------------------------------------
# Huella del repositorio
# ---------------------------------------------------------------------------
def _is_source_file(path: Path, root: Path) -> bool:
    """Indica si un ``.java`` pertenece al codigo analizable del repositorio."""
    try:
        relative = path.relative_to(root)
    except ValueError:
        return False
    if path.name == "package-info.java":
        return True
    parts = relative.as_posix()
    for excluded in _EXCLUDED_DIRS:
        if parts.startswith(excluded + "/") or f"/{excluded}/" in parts:
            return False
    return True


def _sha1_of_bytes(path: Path) -> str:
    """SHA-1 del contenido de un archivo (lectura por bloques)."""
    digest = hashlib.sha1()
    try:
        with path.open("rb") as handle:
            for chunk in iter(lambda: handle.read(65536), b""):
                digest.update(chunk)
    except OSError:
        return ""
    return digest.hexdigest()


def compute_repo_fingerprint(
    repo_root: os.PathLike, use_git: bool = True, max_hashed_files: int = 20000
) -> Fingerprint:
    """Calcula la huella que identifica el contenido analizado.

    Precedencia: ``git_head`` (clon superficial: HEAD identifica la revision),
    ``content_hash`` (hash de rutas y contenidos) y ``metadata_hash`` para
    repositorios con mas de ``max_hashed_files`` archivos.
    """
    root = Path(repo_root)

    # 1) Clon de git: HEAD es exacto y no requiere leer archivos.
    if use_git and (root / ".git").exists():
        code, output = _run_quiet(["git", "-C", str(root), "rev-parse", "HEAD"])
        if code == 0 and output.strip():
            return Fingerprint(output.strip().splitlines()[0].strip(), "git_head")

    # 2) Sin git: hash del conjunto de fuentes relevantes.
    try:
        sources = sorted(path for path in root.rglob("*.java") if _is_source_file(path, root))
    except OSError:
        sources = []

    if len(sources) > max_hashed_files:
        total = 0
        newest = 0.0
        for path in sources:
            try:
                stat = path.stat()
            except OSError:
                continue
            total += stat.st_size
            newest = max(newest, stat.st_mtime)
        payload = f"{len(sources)}:{total}:{int(newest)}"
        return Fingerprint(hashlib.sha256(payload.encode("utf-8")).hexdigest(), "metadata_hash")

    digest = hashlib.sha256()
    for path in sources:
        relative = path.relative_to(root).as_posix()
        digest.update(relative.encode("utf-8", errors="replace"))
        digest.update(b"\x00")
        digest.update(_sha1_of_bytes(path).encode("ascii"))
        digest.update(b"\n")
    return Fingerprint(digest.hexdigest(), "content_hash")


# ---------------------------------------------------------------------------
# Cache por repositorio
# ---------------------------------------------------------------------------
def resolve_cache_dir(config: SpoonConfig, default_root: Optional[os.PathLike] = None) -> Optional[Path]:
    """Resuelve la raiz de cache. ``--spoon_cache_dir none`` la deshabilita."""
    raw = config.cache_dir if config.cache_dir is not None else os.environ.get(CACHE_ENV_VAR)
    if raw is not None and str(raw).strip().lower() in {"none", "off", "disabled", ""}:
        return None
    if raw:
        return Path(raw)
    if default_root is None:
        return None
    return Path(default_root) / "_spoon_cache"


class SpoonCache:
    """Cache de documentos por repositorio y huella de contenido."""

    def __init__(self, root: Path, repo_id: Any, fingerprint: Fingerprint) -> None:
        self.root = Path(root)
        self.repo_id = str(repo_id)
        self.fingerprint = fingerprint
        self.directory = self.root / self.repo_id / fingerprint.value[:16]

    @property
    def document_path(self) -> Path:
        """Ruta del JSON cacheado."""
        return self.directory / "spoon_analysis.json"

    @property
    def meta_path(self) -> Path:
        """Ruta de los metadatos del cache."""
        return self.directory / "meta.json"

    def read(self) -> Optional[Dict[str, Any]]:
        """Devuelve el documento si es valido y corresponde a la huella actual."""
        try:
            meta = json.loads(self.meta_path.read_text(encoding="utf-8"))
            if meta.get("fingerprint") != self.fingerprint.value:
                return None
            document = json.loads(self.document_path.read_text(encoding="utf-8"))
            validate_document(document)
            return document
        except (OSError, ValueError, SpoonSchemaError):
            # Una entrada corrupta o incompleta se trata como miss, nunca como error.
            return None

    def write(self, document: Dict[str, Any], meta: Dict[str, Any]) -> None:
        """Publica el documento y sus metadatos con reemplazo atomico."""
        self.directory.mkdir(parents=True, exist_ok=True)
        payload = dict(meta)
        payload.setdefault("fingerprint", self.fingerprint.value)
        payload.setdefault("fingerprint_strategy", self.fingerprint.strategy)

        temporary = self.document_path.with_name(
            self.document_path.name + f".tmp-{os.getpid()}"
        )
        try:
            temporary.write_text(
                json.dumps(document, ensure_ascii=False), encoding="utf-8"
            )
            os.replace(temporary, self.document_path)
            # El meta se escribe al final: si falta, el hit se considera invalido.
            self.meta_path.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
        except BaseException:
            # Nunca se deja un temporal huerfano si la publicacion falla.
            try:
                temporary.unlink(missing_ok=True)
            except OSError:
                pass
            raise

    def temp_output(self) -> Path:
        """Ruta temporal para que el JAR escriba antes de publicar el cache."""
        self.directory.mkdir(parents=True, exist_ok=True)
        return self.document_path.with_name(
            self.document_path.name + f".pending-{os.getpid()}"
        )


# ---------------------------------------------------------------------------
# Validacion del contrato
# ---------------------------------------------------------------------------
def validate_document(document: Any) -> Dict[str, Any]:
    """Valida el contrato minimo y las invariantes del documento.

    Lanza :class:`SpoonSchemaError` si el documento no puede consumirse.
    """
    if not isinstance(document, dict):
        raise SpoonSchemaError("document is not a JSON object")

    version = str(document.get("schema_version", ""))
    if not version.startswith(SUPPORTED_SCHEMA_MAJOR + "."):
        raise SpoonSchemaError(f"unsupported schema_version: {version!r}")

    for key in ("generator", "environment", "repo", "stats", "files", "index"):
        if key not in document:
            raise SpoonSchemaError(f"missing required key: {key}")

    stats = document.get("stats") or {}
    total = stats.get("invocations_total")
    resolved = stats.get("invocations_resolved")
    unresolved = stats.get("invocations_unresolved")
    if None not in (total, resolved, unresolved) and int(total) != int(resolved) + int(unresolved):
        raise SpoonSchemaError(
            f"invocation counters are inconsistent: {total} != {resolved} + {unresolved}"
        )

    declared = 0
    for file_entry in document.get("files") or []:
        declared += len(file_entry.get("types") or [])
    if "types" in stats and int(stats.get("types", 0)) != declared:
        raise SpoonSchemaError(
            f"stats.types ({stats.get('types')}) does not match declared types ({declared})"
        )
    return document


# ---------------------------------------------------------------------------
# Ejecucion del JAR
# ---------------------------------------------------------------------------
def _sanitized_env() -> Dict[str, str]:
    """Entorno del subproceso sin variables que alteren el arranque del JVM."""
    environment = dict(os.environ)
    for variable in ("CLASSPATH", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        environment.pop(variable, None)
    return environment


def _terminate_process_tree(process: subprocess.Popen) -> None:
    """Mata el JVM y sus hijos (Windows) o el grupo (POSIX)."""
    if process.poll() is not None:
        return
    try:
        if os.name == "nt":
            subprocess.run(
                ["taskkill", "/F", "/T", "/PID", str(process.pid)],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                check=False,
            )
        else:
            os.killpg(os.getpgid(process.pid), 9)
    except (OSError, AttributeError):
        pass
    finally:
        try:
            process.kill()
        except OSError:
            pass


def run_spoon(
    repo_root: os.PathLike,
    output_json: os.PathLike,
    config: SpoonConfig,
    jar: Optional[Path] = None,
    java_bin: Optional[str] = None,
) -> Path:
    """Ejecuta el JAR y devuelve la ruta del JSON generado.

    Lanza :class:`SpoonTimeoutError` o :class:`SpoonExecutionError`; el llamador
    de alto nivel los traduce a :class:`SpoonResult`.
    """
    root = Path(repo_root)
    output = Path(output_json)
    jar_path = Path(jar) if jar is not None else resolve_jar(config, root)
    if jar_path is None:
        raise SpoonExecutionError(-1, "", "Spoon jar not found")

    java = java_bin or java_executable(config)
    output.parent.mkdir(parents=True, exist_ok=True)

    # 1) Lista de argumentos (nunca shell=True): evita problemas de quoting en Windows.
    command: List[str] = [
        java,
        *config.jvm_args,
        "-jar",
        str(jar_path),
        "--project",
        str(root),
        "--output",
        str(output),
        "--compliance",
        str(config.compliance),
        "--compliance-cascade",
        "true",
        "--encoding",
        str(config.encoding),
        "--max-files",
        str(config.max_files),
        "--max-file-size-mb",
        str(config.max_file_size_mb),
    ]

    creation_flags = 0
    if os.name == "nt":
        creation_flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        # Grupo propio para poder matar el arbol completo en timeouts.
        creation_flags |= getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)

    process = subprocess.Popen(
        command,
        cwd=str(root),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        env=_sanitized_env(),
        creationflags=creation_flags,
        start_new_session=(os.name != "nt"),
    )

    try:
        _, stderr = process.communicate(timeout=config.timeout_s)
    except subprocess.TimeoutExpired:
        # 2) El JVM se mata explicitamente; communicate limpia los pipes.
        _terminate_process_tree(process)
        try:
            _, stderr = process.communicate(timeout=10)
        except subprocess.TimeoutExpired:
            stderr = ""
        raise SpoonTimeoutError(
            f"spoon-analyzer timed out after {config.timeout_s}s (repo={root})"
        )

    if process.returncode != 0:
        raise SpoonExecutionError(process.returncode, (stderr or "")[-4000:])

    if not output.is_file() or output.stat().st_size == 0:
        raise SpoonExecutionError(0, (stderr or "")[-4000:], "spoon-analyzer produced no output")

    return output


# ---------------------------------------------------------------------------
# API de alto nivel
# ---------------------------------------------------------------------------
def analyze_repo_safely(
    repo_root: os.PathLike,
    repo_id: Any,
    cache_root: Optional[os.PathLike],
    config: SpoonConfig,
) -> SpoonResult:
    """Analiza un repositorio sin lanzar excepciones.

    Estados devueltos: ``disabled``, ``unavailable``, ``timeout``, ``error``,
    ``schema_mismatch`` u ``ok``. En cualquier estado distinto de ``ok`` el
    pipeline sigue funcionando con tree-sitter.
    """
    started = time.monotonic()

    def elapsed_ms() -> int:
        return int((time.monotonic() - started) * 1000)

    # 1) Modo off: cero acceso a disco y cero subprocesos.
    if not config.enabled:
        return SpoonResult(status=STATUS_DISABLED, duration_ms=elapsed_ms(), mode=config.mode)

    # 2) Disponibilidad de binarios, con motivo accionable.
    jar = resolve_jar(config, repo_root)
    available, reason = describe_availability(config, repo_root)
    if not available:
        return SpoonResult(
            status=STATUS_UNAVAILABLE,
            duration_ms=elapsed_ms(),
            error_detail=reason,
            jar_path=str(jar) if jar else None,
            mode=config.mode,
        )
    java_bin = java_executable(config)

    # 3) Huella del repositorio; si falla, se analiza igual con huella vacia.
    root = Path(repo_root)
    try:
        fingerprint = compute_repo_fingerprint(root)
    except Exception as error:  # noqa: BLE001 - la huella nunca debe romper el minado
        fingerprint = Fingerprint(value="unknown", strategy="unavailable")
        _ = error

    cache = SpoonCache(Path(cache_root), repo_id, fingerprint) if cache_root else None

    # 4) Hit de cache validado (esquema + huella + integridad).
    if cache is not None:
        cached_document = cache.read()
        if cached_document is not None:
            return SpoonResult(
                status=STATUS_OK,
                data=cached_document,
                diagnostics=list(cached_document.get("diagnostics") or []),
                duration_ms=elapsed_ms(),
                fingerprint=fingerprint.value,
                fingerprint_strategy=fingerprint.strategy,
                cached=True,
                jar_path=str(jar) if jar else None,
                mode=config.mode,
            )

    temp_directory: Optional[Path] = None
    try:
        # 5) Ejecucion real, escribiendo en un temporal del cache (o de tmp).
        if cache is not None:
            output_path = cache.temp_output()
        else:
            temp_directory = Path(tempfile.mkdtemp(prefix="dynamtests-spoon-"))
            output_path = temp_directory / "spoon_analysis.json"

        run_spoon(root, output_path, config, jar=jar, java_bin=java_bin)

        document = json.loads(output_path.read_text(encoding="utf-8"))
        validate_document(document)

        # 6) Publicacion en cache solo con documento valido.
        if cache is not None:
            cache.write(
                document,
                {
                    "schema_version": document.get("schema_version"),
                    "generator": document.get("generator"),
                    "environment": {
                        "compliance_level_effective": (document.get("environment") or {}).get(
                            "compliance_level_effective"
                        ),
                        "runtime_java_version": (document.get("environment") or {}).get(
                            "runtime_java_version"
                        ),
                    },
                    "status": STATUS_OK,
                    "exit_code": 0,
                    "duration_ms": elapsed_ms(),
                    "written_at_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                },
            )

        return SpoonResult(
            status=STATUS_OK,
            data=document,
            diagnostics=list(document.get("diagnostics") or []),
            duration_ms=elapsed_ms(),
            fingerprint=fingerprint.value,
            fingerprint_strategy=fingerprint.strategy,
            cached=False,
            exit_code=0,
            jar_path=str(jar) if jar else None,
            mode=config.mode,
        )
    except SpoonTimeoutError as error:
        return SpoonResult(
            status=STATUS_TIMEOUT,
            duration_ms=elapsed_ms(),
            fingerprint=fingerprint.value,
            fingerprint_strategy=fingerprint.strategy,
            error_detail=str(error),
            jar_path=str(jar) if jar else None,
            mode=config.mode,
        )
    except SpoonExecutionError as error:
        return SpoonResult(
            status=STATUS_ERROR,
            duration_ms=elapsed_ms(),
            fingerprint=fingerprint.value,
            fingerprint_strategy=fingerprint.strategy,
            exit_code=error.exit_code,
            error_detail=(error.stderr_tail or str(error))[-2000:],
            jar_path=str(jar) if jar else None,
            mode=config.mode,
        )
    except SpoonSchemaError as error:
        return SpoonResult(
            status=STATUS_SCHEMA_MISMATCH,
            duration_ms=elapsed_ms(),
            fingerprint=fingerprint.value,
            fingerprint_strategy=fingerprint.strategy,
            error_detail=str(error),
            jar_path=str(jar) if jar else None,
            mode=config.mode,
        )
    except (OSError, ValueError, json.JSONDecodeError) as error:
        return SpoonResult(
            status=STATUS_ERROR,
            duration_ms=elapsed_ms(),
            fingerprint=fingerprint.value,
            fingerprint_strategy=fingerprint.strategy,
            error_detail=f"{type(error).__name__}: {error}"[-2000:],
            jar_path=str(jar) if jar else None,
            mode=config.mode,
        )
    finally:
        # 7) Limpieza de temporales en cualquier desenlace.
        if cache is not None:
            try:
                cache.temp_output().unlink(missing_ok=True)
            except OSError:
                pass
        if temp_directory is not None:
            shutil.rmtree(temp_directory, ignore_errors=True)


def status_summary(result: SpoonResult) -> str:
    """Linea de log compacta con el desenlace de Spoon para la etapa 1."""
    parts = [f"Spoon: status={result.status}"]
    if result.cached:
        parts.append("cached=1")
    if result.fingerprint:
        parts.append(f"fingerprint={result.fingerprint[:12]}")
    if result.duration_ms:
        parts.append(f"duration_ms={result.duration_ms}")
    if result.error_detail:
        parts.append(f"detail={result.error_detail.splitlines()[0][:180]}")
    return " ".join(parts)


if __name__ == "__main__":  # pragma: no cover - utilidad manual
    import argparse

    parser = argparse.ArgumentParser(description="Run the DynaMTests Spoon analyzer on a repository")
    parser.add_argument("repo", help="repository root")
    parser.add_argument("--repo-id", default="local")
    parser.add_argument("--cache-dir", default=None)
    parser.add_argument("--jar", default=None)
    parser.add_argument("--timeout", type=int, default=DEFAULT_TIMEOUT_S)
    parser.add_argument("--compliance", default="auto")
    arguments = parser.parse_args()

    configuration = SpoonConfig(
        enabled=True,
        jar_path=arguments.jar,
        timeout_s=arguments.timeout,
        compliance=arguments.compliance,
        cache_dir=arguments.cache_dir,
    )
    outcome = analyze_repo_safely(arguments.repo, arguments.repo_id, arguments.cache_dir, configuration)
    print(status_summary(outcome))
    if outcome.ok:
        stats = outcome.data.get("stats", {}) if outcome.data else {}
        print(json.dumps(stats, indent=2))
        sys.exit(0)
    sys.exit(1)
