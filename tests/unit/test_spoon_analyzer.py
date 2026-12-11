"""Unit tests for the Spoon client (``U-SPN-*``).

Target
------
[`spoon_analyzer.py`](spoon_analyzer.py:1): JAR resolution, availability probe,
fingerprinting, cache, timeouts and the error taxonomy that keeps the mining
stage alive when Spoon fails.

Hermeticity
-----------
No JVM is started and no JAR is required: every test either monkeypatches the
subprocess layer or the high level ``run_spoon`` function. Everything is written
below ``tmp_path``.
"""

from __future__ import annotations

import json
import subprocess
from pathlib import Path

import pytest

import spoon_analyzer
from helpers.spoon_helpers import make_spoon_document
from spoon_analyzer import SpoonConfig

pytestmark = pytest.mark.unit


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------
def _prepare_repo(tmp_path: Path, java_files=("src/main/com/example/A.java",)) -> Path:
    """Create a fake repository with Java sources and a fake analyzer jar."""
    root = tmp_path / "repo"
    for relative in java_files:
        path = root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("package com.example; class A { void m() {} }\n", encoding="utf-8")
    jar = root / "tools" / "spoon" / "spoon-analyzer-1.0.0-shaded.jar"
    jar.parent.mkdir(parents=True, exist_ok=True)
    jar.write_bytes(b"fake-jar")
    return root


def _stub_availability(monkeypatch) -> None:
    """Avoid probing a real JDK: the availability decision is not under test here."""
    monkeypatch.setattr(
        spoon_analyzer, "describe_availability", lambda config, repo_root=None: (True, "stub")
    )
    monkeypatch.setattr(spoon_analyzer, "java_executable", lambda config: "java")


def _fake_runner(document, calls, output_writer=None):
    """Return a ``run_spoon`` replacement that records calls and writes *document*."""

    def _run(repo_root, output_json, config, jar=None, java_bin=None):
        calls.append(Path(repo_root))
        output = Path(output_json)
        output.parent.mkdir(parents=True, exist_ok=True)
        if output_writer is not None:
            output_writer(output)
        else:
            output.write_text(json.dumps(document), encoding="utf-8")
        return output

    return _run


# ---------------------------------------------------------------------------
# U-SPN-01 .. U-SPN-02: resolution and availability
# ---------------------------------------------------------------------------
def test_u_spn_01_resolve_jar_precedence(tmp_path, monkeypatch):
    """U-SPN-01: flag > environment > ``tools/spoon`` glob (highest version first)."""
    monkeypatch.delenv(spoon_analyzer.JAR_ENV_VAR, raising=False)
    tools = tmp_path / "tools" / "spoon"
    tools.mkdir(parents=True)
    (tools / "spoon-analyzer-1.0.0-shaded.jar").write_bytes(b"a")
    newest = tools / "spoon-analyzer-1.10.0-shaded.jar"
    newest.write_bytes(b"b")

    assert spoon_analyzer.resolve_jar(SpoonConfig(), tmp_path) == newest

    alternative = tmp_path / "alt.jar"
    alternative.write_bytes(b"c")
    monkeypatch.setenv(spoon_analyzer.JAR_ENV_VAR, str(alternative))
    assert spoon_analyzer.resolve_jar(SpoonConfig(), tmp_path) == alternative

    flagged = tmp_path / "flag.jar"
    flagged.write_bytes(b"d")
    assert spoon_analyzer.resolve_jar(SpoonConfig(jar_path=str(flagged)), tmp_path) == flagged

    # An explicit flag that does not exist is an error signal, not a silent fallback.
    missing = SpoonConfig(jar_path=str(tmp_path / "missing.jar"))
    assert spoon_analyzer.resolve_jar(missing, tmp_path) is None


def test_u_spn_02_unavailable_without_jar_never_spawns(tmp_path, monkeypatch):
    """U-SPN-02: without a JAR the probe returns ``False`` and starts no process."""

    def _forbidden(*_args, **_kwargs):
        raise AssertionError("no subprocess may run when the jar is missing")

    monkeypatch.setattr(spoon_analyzer.subprocess, "run", _forbidden)
    monkeypatch.setattr(spoon_analyzer.subprocess, "Popen", _forbidden)
    monkeypatch.delenv(spoon_analyzer.JAR_ENV_VAR, raising=False)
    spoon_analyzer.clear_availability_cache()

    empty = tmp_path / "empty_repo"
    empty.mkdir()
    assert spoon_analyzer.is_available(SpoonConfig(), empty) is False

    result = spoon_analyzer.analyze_repo_safely(empty, "1", None, SpoonConfig(enabled=True))
    assert result.status == spoon_analyzer.STATUS_UNAVAILABLE
    assert "spoon-analyzer-*-shaded.jar" in (result.error_detail or "")
    spoon_analyzer.clear_availability_cache()


# ---------------------------------------------------------------------------
# U-SPN-03 .. U-SPN-05: timeouts, exit codes and contract validation
# ---------------------------------------------------------------------------
def test_u_spn_03_timeout_kills_the_process_and_maps_to_status(tmp_path, monkeypatch):
    """U-SPN-03: a timeout kills the JVM and surfaces ``status='timeout'``."""
    jar = tmp_path / "jar.jar"
    jar.write_bytes(b"x")

    class _FakeProcess:
        def __init__(self, *args, **kwargs):
            self.pid = 4321
            self.returncode = None
            self.killed = False
            self._calls = 0

        def communicate(self, timeout=None):
            self._calls += 1
            if self._calls == 1:
                raise subprocess.TimeoutExpired("java", timeout)
            self.returncode = -9
            return ("", "")

        def poll(self):
            return self.returncode

        def kill(self):
            self.killed = True

    process = _FakeProcess()
    monkeypatch.setattr(spoon_analyzer.subprocess, "Popen", lambda *a, **k: process)
    monkeypatch.setattr(spoon_analyzer.subprocess, "run", lambda *a, **k: None)
    monkeypatch.setattr(spoon_analyzer.os, "killpg", lambda *a, **k: None, raising=False)
    monkeypatch.setattr(spoon_analyzer.os, "getpgid", lambda pid: pid, raising=False)

    with pytest.raises(spoon_analyzer.SpoonTimeoutError):
        spoon_analyzer.run_spoon(
            tmp_path,
            tmp_path / "out.json",
            SpoonConfig(enabled=True, timeout_s=1),
            jar=jar,
            java_bin="java",
        )
    assert process.killed is True

    # The high level API translates the exception into a status, never re-raises.
    root = _prepare_repo(tmp_path)
    _stub_availability(monkeypatch)
    monkeypatch.setattr(
        spoon_analyzer,
        "run_spoon",
        lambda *a, **k: (_ for _ in ()).throw(spoon_analyzer.SpoonTimeoutError("timed out")),
    )
    result = spoon_analyzer.analyze_repo_safely(root, "1", None, SpoonConfig(enabled=True))
    assert result.status == spoon_analyzer.STATUS_TIMEOUT
    assert "timed out" in (result.error_detail or "")


def test_u_spn_04_non_zero_exit_maps_to_error_with_stderr(tmp_path, monkeypatch):
    """U-SPN-04: exit code 6 is preserved and stderr is exposed to the log."""
    root = _prepare_repo(tmp_path)
    _stub_availability(monkeypatch)
    monkeypatch.setattr(
        spoon_analyzer,
        "run_spoon",
        lambda *a, **k: (_ for _ in ()).throw(
            spoon_analyzer.SpoonExecutionError(6, "boom: model build failed")
        ),
    )

    result = spoon_analyzer.analyze_repo_safely(root, "1", None, SpoonConfig(enabled=True))
    assert result.status == spoon_analyzer.STATUS_ERROR
    assert result.exit_code == 6
    assert "boom" in (result.error_detail or "")


def test_u_spn_05_invalid_json_and_schema_mismatch(tmp_path, monkeypatch):
    """U-SPN-05: truncated JSON is an error; a ``2.x`` schema is a mismatch."""
    root = _prepare_repo(tmp_path)
    _stub_availability(monkeypatch)

    # (a) Truncated document.
    monkeypatch.setattr(
        spoon_analyzer,
        "run_spoon",
        _fake_runner(None, [], output_writer=lambda path: path.write_text("{not-json", encoding="utf-8")),
    )
    error_result = spoon_analyzer.analyze_repo_safely(root, "1", None, SpoonConfig(enabled=True))
    assert error_result.status == spoon_analyzer.STATUS_ERROR
    assert "JSONDecodeError" in (error_result.error_detail or "")

    # (b) Document with an incompatible major version.
    future = make_spoon_document(schema_version="2.0.0")
    monkeypatch.setattr(spoon_analyzer, "run_spoon", _fake_runner(future, []))
    mismatch = spoon_analyzer.analyze_repo_safely(root, "1", None, SpoonConfig(enabled=True))
    assert mismatch.status == spoon_analyzer.STATUS_SCHEMA_MISMATCH
    assert "2.0.0" in (mismatch.error_detail or "")


# ---------------------------------------------------------------------------
# U-SPN-06 .. U-SPN-09: cache behaviour
# ---------------------------------------------------------------------------
def test_u_spn_06_cache_hit_skips_the_second_run(tmp_path, monkeypatch):
    """U-SPN-06: same ``repo_id`` and fingerprint -> one execution, second hit."""
    root = _prepare_repo(tmp_path)
    cache_root = tmp_path / "cache"
    _stub_availability(monkeypatch)
    document = make_spoon_document()
    calls = []
    monkeypatch.setattr(spoon_analyzer, "run_spoon", _fake_runner(document, calls))

    first = spoon_analyzer.analyze_repo_safely(root, "repo-1", cache_root, SpoonConfig(enabled=True))
    second = spoon_analyzer.analyze_repo_safely(root, "repo-1", cache_root, SpoonConfig(enabled=True))

    assert first.status == spoon_analyzer.STATUS_OK
    assert first.cached is False
    assert second.status == spoon_analyzer.STATUS_OK
    assert second.cached is True
    assert second.data == first.data
    assert len(calls) == 1


def test_u_spn_07_content_change_invalidates_the_cache(tmp_path, monkeypatch):
    """U-SPN-07: editing a source file changes the fingerprint and re-runs."""
    root = _prepare_repo(tmp_path)
    cache_root = tmp_path / "cache"
    _stub_availability(monkeypatch)
    calls = []
    monkeypatch.setattr(spoon_analyzer, "run_spoon", _fake_runner(make_spoon_document(), calls))

    first = spoon_analyzer.analyze_repo_safely(root, "repo-1", cache_root, SpoonConfig(enabled=True))
    source = root / "src" / "main" / "com" / "example" / "A.java"
    source.write_text(source.read_text(encoding="utf-8") + "// changed\n", encoding="utf-8")
    second = spoon_analyzer.analyze_repo_safely(root, "repo-1", cache_root, SpoonConfig(enabled=True))

    assert first.fingerprint != second.fingerprint
    assert first.fingerprint_strategy == "content_hash"
    assert second.cached is False
    assert len(calls) == 2


def test_u_spn_08_cache_publication_is_atomic(tmp_path, monkeypatch):
    """U-SPN-08: a failing ``os.replace`` leaves no final document and no temp file."""
    root = _prepare_repo(tmp_path)
    cache_root = tmp_path / "cache"
    _stub_availability(monkeypatch)
    monkeypatch.setattr(spoon_analyzer, "run_spoon", _fake_runner(make_spoon_document(), []))

    def _fail_replace(*_args, **_kwargs):
        raise OSError("simulated crash")

    monkeypatch.setattr(spoon_analyzer.os, "replace", _fail_replace)

    result = spoon_analyzer.analyze_repo_safely(root, "repo-1", cache_root, SpoonConfig(enabled=True))
    assert result.status == spoon_analyzer.STATUS_ERROR
    assert "simulated crash" in (result.error_detail or "")

    documents = list((cache_root / "repo-1").rglob("spoon_analysis.json"))
    temporaries = list((cache_root / "repo-1").rglob("*.tmp-*"))
    assert documents == []
    # The pending output is cleaned by the ``finally`` block of the analyzer.
    assert temporaries == []


def test_u_spn_09_disabled_mode_never_touches_spoon(tmp_path, monkeypatch):
    """U-SPN-09: ``enabled=False`` returns ``disabled`` with zero side effects."""
    root = _prepare_repo(tmp_path)
    monkeypatch.setattr(
        spoon_analyzer,
        "run_spoon",
        lambda *a, **k: (_ for _ in ()).throw(AssertionError("must not run")),
    )

    result = spoon_analyzer.analyze_repo_safely(root, "1", tmp_path / "cache", SpoonConfig(enabled=False))
    assert result.status == spoon_analyzer.STATUS_DISABLED
    assert result.data is None
    assert not (tmp_path / "cache").exists()


# ---------------------------------------------------------------------------
# U-SPN-10 .. U-SPN-12: fingerprint strategies and process contract
# ---------------------------------------------------------------------------
def test_u_spn_10_git_head_fingerprint_is_used_for_clones(tmp_path, monkeypatch):
    """U-SPN-10: a ``.git`` directory makes the fingerprint the HEAD revision."""
    root = tmp_path / "clone"
    (root / ".git").mkdir(parents=True)
    (root / "src").mkdir()
    (root / "src" / "A.java").write_text("class A {}\n", encoding="utf-8")
    monkeypatch.setattr(spoon_analyzer, "_run_quiet", lambda *a, **k: (0, "abc123def456\n"))

    first = spoon_analyzer.compute_repo_fingerprint(root)
    second = spoon_analyzer.compute_repo_fingerprint(root)

    assert first.strategy == "git_head"
    assert first.value == "abc123def456"
    assert first == second


def test_u_spn_11_content_hash_fingerprint_changes_with_content(tmp_path):
    """U-SPN-11: without git the fingerprint hashes relative paths and contents."""
    root = tmp_path / "plain"
    (root / "src").mkdir(parents=True)
    first_file = root / "src" / "A.java"
    second_file = root / "src" / "B.java"
    first_file.write_text("class A {}\n", encoding="utf-8")
    second_file.write_text("class B {}\n", encoding="utf-8")

    first = spoon_analyzer.compute_repo_fingerprint(root)
    assert first.strategy == "content_hash"
    assert spoon_analyzer.compute_repo_fingerprint(root) == first

    first_file.write_text("class A { int x; }\n", encoding="utf-8")
    assert spoon_analyzer.compute_repo_fingerprint(root).value != first.value


def test_u_spn_12_process_is_started_without_shell(tmp_path, monkeypatch):
    """U-SPN-12: the JVM is started with an argument list, ``cwd`` and UTF-8 pipes."""
    jar = tmp_path / "jar.jar"
    jar.write_bytes(b"x")
    root = tmp_path / "repo"
    root.mkdir()
    captured = {}

    class _RecordingProcess:
        def __init__(self, args, **kwargs):
            captured["args"] = args
            captured["kwargs"] = kwargs
            self.args = args
            self.returncode = 0
            self.pid = 99

        def communicate(self, timeout=None):
            output = Path(self.args[self.args.index("--output") + 1])
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_text(json.dumps(make_spoon_document()), encoding="utf-8")
            return ("", "")

        def poll(self):
            return self.returncode

    monkeypatch.setattr(spoon_analyzer.subprocess, "Popen", _RecordingProcess)

    output = spoon_analyzer.run_spoon(
        root, tmp_path / "out.json", SpoonConfig(enabled=True), jar=jar, java_bin="java"
    )

    args = captured["args"]
    kwargs = captured["kwargs"]
    assert isinstance(args, list)
    assert args[0] == "java"
    assert "-jar" in args and str(jar) in args
    assert "--project" in args and "--compliance" in args
    assert not kwargs.get("shell", False)
    assert kwargs.get("cwd") == str(root)
    assert kwargs.get("encoding") == "utf-8"
    assert kwargs.get("text") is True
    assert output.is_file()
