# === work-package-B (ccqwen) ===
"""Marker-line reporting for alphafrog_finance — the SOLE generator of
``__AF_FINANCE_RESULT_v1__`` lines in the library (Spec §6, contract §4).

Both ``report()`` and ``report_custom()`` share one encoder and one marker
prefix (contract §4.1): each call writes a single line
``__AF_FINANCE_RESULT_v1__`` + single-line JSON to stdout and returns it.

Field rules (contract §4.3, frozen at CONTRACT_BASE_SHA 7c695371):
  * ``schemaVersion="1"`` lives in each record JSON, never in channel metadata;
  * ``report()`` auto-fills the full method triple (methodId/methodVersion/
    specDigest) from the in-package static method specs — callers
    can never override it; evidence is always ``LIBRARY_CALL_DECLARED``;
  * ``report_custom()`` requires formula_description/input_refs/output_unit
    (plus value); non-empty ``checks`` -> ``CUSTOM_WITH_CHECKS``, otherwise
    ``CUSTOM_UNVERIFIED``; a source association can never upgrade evidence;
  * ``report_custom()`` optionally carries the COMPLETE method triple
    (method_id + method_version + spec_digest), all-or-none: any partial
    combination raises ValueError and emits nothing; the triple never changes
    the CUSTOM_* evidence levels (contract §4.3);
  * all v1 field bounds (non-empty source, entry counts, E-schema code-point
    caps, UTF-8 byte lengths) are enforced BEFORE emit so the library never
    emits a record that the Java v1 schema check would reject as a whole
    batch (contract §7, §9);
  * ``sourceResolverToolCallId`` is emitted only when provided (camelCase);
  * ``environmentId`` comes from the read-only task environment file written
    by the single source of truth ``runtime_environment.py`` (work package D);
  * no legacy field names (adviceId/adviceDurable etc., contract §4.1);
  * serialization is UTF-8 with compact separators (ensure_ascii=False) and
    allow_nan=False, which keeps payload bytes — and therefore rawDigest/
    recordDigest — deterministic and fails CLOSED (ValueError, nothing
    emitted) on any NaN/±Infinity smuggled into an open payload;
"""
from __future__ import annotations

import json
import math
import os
import re
from typing import Any, List, Mapping, Optional, Sequence, Tuple

from .checks import check_finite, check_unit
from .models import FinanceMetricResult

MARKER = "__AF_FINANCE_RESULT_v1__"
SCHEMA_VERSION = "1"

EVIDENCE_LIBRARY = "LIBRARY_CALL_DECLARED"
EVIDENCE_CUSTOM_WITH_CHECKS = "CUSTOM_WITH_CHECKS"
EVIDENCE_CUSTOM_UNVERIFIED = "CUSTOM_UNVERIFIED"

# Pre-emit v1 schema limits (codex must-fix 0c147646 ITEM 3). Contract §4.3
# (frozen at CONTRACT_BASE_SHA 7c695371) requires ``unit`` to be a non-empty
# string and declares ``inputRefs`` a bounded string array and ``checks`` a
# bounded object; contract §7 validation step 6 rejects every record whose
# JSON violates the v1 field rules, and per the §9 failure matrix a single
# schema-invalid record makes the WHOLE batch unpresentable. The report
# functions therefore reject these cases BEFORE emitting, instead of leaving
# obviously invalid records for the Java side to reject as a whole batch.
# The concrete numbers are the B-gate guard values mandated by the cross-
# module review: 128 mirrors the frozen batch record cap (recordChannelMaxRecords,
# contract §13 / python-sandbox config); string lengths are measured in UTF-8
# bytes because the channel accounts rawPayload bytes (contract §4.2). These
# byte guards are supplemented (never replaced) by the E-schema code-point
# layer below (codex must-fix b4b48852; agentPlatformShared .../finance/
# records/metric-record-v1.schema.json, Spec §9.2). Note the byte limits do
# NOT imply the schema caps for ASCII-heavy values: a 100-code-point ASCII
# unit is only 100 bytes yet violates the schema maxLength 96.
_MAX_INPUT_REFS = 128
_MAX_INPUT_REF_BYTES = 512
_MAX_FORMULA_DESCRIPTION_BYTES = 4096
_MAX_PARAMETER_ENTRIES = 128
_MAX_CHECK_ENTRIES = 128
_MAX_UNIT_BYTES = 128
_MAX_ENVIRONMENT_ID_BYTES = 512

# E-schema code-point limits (codex must-fix b4b48852). The Java consumer
# validates records against E's FROZEN metric-record-v1.schema.json, whose
# JSON Schema ``maxLength`` counts Unicode CODE POINTS — exactly Python
# ``len(str)`` — not UTF-8 bytes. Every limit below was verified VERBATIM
# against the frozen schema field table: unit 96, environmentId 256,
# sourceResolverToolCallId 160, inputRefs items minLength 1 / maxLength 512,
# methodId 160, methodVersion 64, specDigest 160 + pattern
# ^sha256:[0-9A-Za-z._:-]+$. The pre-existing UTF-8 byte checks above remain
# an ADDITIONAL stricter layer where they exist (contract §4.2 byte
# accounting); a record must pass BOTH layers before emit. (formulaDescription
# and the inputRef/unit byte limits already imply their schema code-point caps
# only insofar as bytes >= code points; where the schema cap is SMALLER than
# the byte limit — unit 96 < 128, environmentId 256 < 512 — the code-point
# check below is the deciding guard.)
_MAX_UNIT_CODE_POINTS = 96
_MAX_ENVIRONMENT_ID_CODE_POINTS = 256
_MAX_SOURCE_RESOLVER_CODE_POINTS = 160
_MAX_INPUT_REF_CODE_POINTS = 512
_MAX_METHOD_ID_CODE_POINTS = 160
_MAX_METHOD_VERSION_CODE_POINTS = 64
_MAX_SPEC_DIGEST_CODE_POINTS = 160
# Frozen schema pattern for specDigest (verbatim from the schema).
_SPEC_DIGEST_PATTERN = re.compile(r"^sha256:[0-9A-Za-z._:-]+$")

# The wrapper (work package C) sets AF_RUNTIME_ENVIRONMENT_FILE to the task's
# read-only environment file before executing user code. The fallback path is
# a placeholder for direct/local use; in the sandbox the env var always wins.
_RUNTIME_ENV_VAR = "AF_RUNTIME_ENVIRONMENT_FILE"
_DEFAULT_RUNTIME_ENVIRONMENT_PATH = "/sandbox/runtime-environment.json"

# In-package method triples: methodId -> {methodVersion, specDigest}.
# Digests and versions match runtime/tests/fixtures/a-generated-resources-v1/index.json
# (the same values as the live formula specs).
_METHOD_SPECS: Mapping[str, Mapping[str, str]] = {
    "finance.crossover.ah_premium": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:177a8c04110c31fc5c7a8e6f05f21cadfe9f56f4015cbbec2e245d15370611e3"
        ),
    },
    "finance.forecast.forward_pe_peg": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:f91c13bbb90f741f347b73788123fe51f718f3d2dbd8a097dbe5fb1997968226"
        ),
    },
    "finance.growth.cagr": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:cff05d88e83b787478edfd0252c414ded02b8236b9b1032126f5cd51c4d7b25e"
        ),
    },
    "finance.momentum.price_momentum": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:7628e0d4df23b4f89002bf0900ea52b1e471b4a780c756bdb7a0101429f4a3e2"
        ),
    },
    "finance.quality.dupont_roe": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:d73018ebeacf1bc1f465fce51b5005fb46f20009ae9440ae3b6c5252e9e30b09"
        ),
    },
    "finance.return.cb_daily_return": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:2bb39c43b399586ac7957e94eb7c773d632d38e4a96bb5f31b3ff8ea63f723e7"
        ),
    },
    "finance.return.etf_adj_return": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:3370e81c12c064cb00bf8953c7cad074136ca357d9d6697091113678b0bec8ab"
        ),
    },
    "finance.return.fund_accum_nav_return": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:53b7613839e145715964ae3777e400f9748a367b862400a3809794b52f41bed9"
        ),
    },
    "finance.risk.annualized_volatility": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:2843745f0c4903083430ef0b4eef6be253b09a4c014c28decbf5884466f0d668"
        ),
    },
    "finance.risk.drawdown_sortino_calmar": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:178380bd64306f323409394ac706782516847c39ea438cb58d48527992bb8c3b"
        ),
    },
    "finance.risk.sharpe_ratio": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:fccc1f0f9264dc90730f7a3b6a35abce2c6f2884c79a3e3b9ce0a7190058db90"
        ),
    },
    "finance.trend.moving_average": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:57d985c96639eeb72a1206bce503d4a57bf1caa83922f261f42779007198e823"
        ),
    },
    "finance.valuation.cb_premium": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:36597d40c478c978358e61325615a64290ac4a0ff36eeee96ac70577b78abf15"
        ),
    },
    "finance.valuation.dividend_yield": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:8c003d379da4532358c366a5a74f7ccbef854dabcf7588cad87fd959ab5eb3db"
        ),
    },
    "finance.valuation.free_float_turnover": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:a849e7ed36b10948dcfdbfffc671196fbc7b6cbfd60b8a76e72a030ef7a50564"
        ),
    },
    "finance.valuation.index_pe_pb": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:cb3e6ae575342747b74b21468a52f6c5352ef6dec4a467a6c345454cb24503c6"
        ),
    },
    "finance.valuation.price_to_book": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:924468f3ba30e8343d988d1e9b7cca6072b5df0be1bffafd3fbd46bfc0ccbf20"
        ),
    },
    "finance.valuation.rolling_pe": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:8b1e5c4dc7a2e3f46895f4907ff63043a4e20e6ab0f3b89bd86dbdfa9a85bcb3"
        ),
    },
}

# Test seam: when not None, _method_specs() returns this mapping instead.
_METHOD_SPECS_CACHE: Optional[Mapping[str, Mapping[str, Any]]] = None


def _runtime_environment_path() -> str:
    return os.environ.get(_RUNTIME_ENV_VAR, _DEFAULT_RUNTIME_ENVIRONMENT_PATH)


def _environment_id() -> str:
    """Read the environment id from the read-only task environment file.

    The file key is snake_case ``environment_id`` (work package D's
    ExecutionEnvironment schema); it is emitted as the camelCase record
    field ``environmentId``. Raises RuntimeError when the file is
    missing/unreadable or lacks the field: the sandbox must always provide
    it (single source of truth, work package D), and emitting a record
    without environmentId would only produce a schema-invalid record
    downstream.
    """
    path = _runtime_environment_path()
    try:
        with open(path, encoding="utf-8") as fh:
            data = json.load(fh)
    except (OSError, ValueError) as exc:
        raise RuntimeError(
            f"cannot read runtime environment file {path!r}: {exc}"
        ) from None
    # The file is written by work package D's runtime_environment.py
    # (single-source ExecutionEnvironment.model_dump()), which uses
    # snake_case keys; the emitted record field is camelCase environmentId.
    environment_id = data.get("environment_id") if isinstance(data, dict) else None
    if not isinstance(environment_id, str) or not environment_id:
        raise RuntimeError(
            f"runtime environment file {path!r} lacks a usable environment_id"
        )
    # Code-point cap first (frozen schema maxLength 256), then the retained
    # stricter B-gate UTF-8 byte layer.
    _validate_code_point_length(
        "environmentId", environment_id, _MAX_ENVIRONMENT_ID_CODE_POINTS
    )
    _validate_byte_length(
        "environmentId", environment_id, _MAX_ENVIRONMENT_ID_BYTES
    )
    return environment_id


def _method_specs() -> Mapping[str, Mapping[str, Any]]:
    """methodId -> {"methodVersion": str, "specDigest": str}."""
    if _METHOD_SPECS_CACHE is not None:
        return _METHOD_SPECS_CACHE
    return _METHOD_SPECS


def _encode_record(fields: Sequence[Tuple[str, Any]]) -> str:
    """MARKER + compact single-line JSON preserving the given field order.

    The encoder runs with ``allow_nan=False`` (codex must-fix bfcfebec):
    ``parameters`` is an OPEN object, so a caller-supplied ``NaN``/``±Infinity``
    would otherwise be printed as the bare tokens ``NaN``/``Infinity`` — not
    valid JSON, and one such record makes the Java consumer reject the WHOLE
    batch (contract §7 step 6, §9 failure matrix). With ``allow_nan=False``,
    ``json.dumps`` raises ValueError BEFORE any bytes are produced, and since
    ``_emit`` prints only the fully-encoded line, the ValueError propagates
    with stdout completely empty (no partial marker). This is the pre-emit
    guarantee: the library never emits a record E/Java would reject.
    """
    payload = json.dumps(
        dict(fields),
        ensure_ascii=False,
        separators=(",", ":"),
        allow_nan=False,
    )
    return payload


def _emit(fields: Sequence[Tuple[str, Any]]) -> str:
    line = _encode_record(fields)
    print(line, flush=True)
    return line


def _validate_byte_length(name: str, value: str, limit: int) -> None:
    """Raise ValueError when the UTF-8 byte length of value exceeds limit.

    Contract §4.2 accounts records in rawPayload UTF-8 bytes, so all string
    bounds here are byte limits, not code-point counts.
    """
    size = len(value.encode("utf-8"))
    if size > limit:
        raise ValueError(
            f"{name} must not exceed {limit} UTF-8 bytes, got {size}"
        )


def _validate_code_point_length(name: str, value: str, limit: int) -> None:
    """Raise ValueError when the code-point length of value exceeds limit.

    E's frozen metric-record-v1.schema.json enforces JSON Schema
    ``maxLength``, which counts Unicode CODE POINTS — Python ``len(str)`` —
    not UTF-8 bytes (codex must-fix b4b48852). This layer mirrors the frozen
    schema field table verbatim; the UTF-8 byte checks remain an additional
    stricter layer where they exist.
    """
    size = len(value)
    if size > limit:
        raise ValueError(
            f"{name} must not exceed {limit} code points, got {size}"
        )


def _validate_method_triple(
    method_id: Any, method_version: Any, spec_digest: Any
) -> None:
    """E-schema field-table validation for a method triple.

    Frozen schema: ``methodId`` minLength 1 / maxLength 160, ``methodVersion``
    minLength 1 / maxLength 64, ``specDigest`` maxLength 160 and pattern
    ^sha256:[0-9A-Za-z._:-]+$ (maxLength counts code points). Applied to BOTH
    the caller-provided custom triple and the in-package library spec before
    emit, so a drifted spec can never produce a record the Java schema
    check would reject.
    """
    for name, value in (("methodId", method_id), ("methodVersion", method_version)):
        if not isinstance(value, str) or not value:
            raise ValueError(f"{name} must be a non-empty string, got {value!r}")
    _validate_code_point_length("methodId", method_id, _MAX_METHOD_ID_CODE_POINTS)
    _validate_code_point_length(
        "methodVersion", method_version, _MAX_METHOD_VERSION_CODE_POINTS
    )
    if not isinstance(spec_digest, str):
        raise ValueError(
            f"specDigest must be a string, got {type(spec_digest).__name__}"
        )
    _validate_code_point_length(
        "specDigest", spec_digest, _MAX_SPEC_DIGEST_CODE_POINTS
    )
    # fullmatch: a trailing newline would sneak past ``$`` in a plain match
    # but must be rejected (the Java pattern does not accept it either).
    if _SPEC_DIGEST_PATTERN.fullmatch(spec_digest) is None:
        raise ValueError(
            "specDigest must match ^sha256:[0-9A-Za-z._:-]+$, got "
            f"{spec_digest!r}"
        )


def _validated_source(source_resolver_tool_call_id: Optional[str]) -> None:
    """A provided source association must be a non-empty string (an empty
    ``sourceResolverToolCallId`` would be schema-invalid, contract §4.3) and
    must respect the frozen schema maxLength of 160 code points."""
    if source_resolver_tool_call_id is None:
        return
    if not isinstance(source_resolver_tool_call_id, str) or not source_resolver_tool_call_id.strip():
        raise ValueError(
            "source_resolver_tool_call_id must be a non-empty string when "
            f"provided, got {source_resolver_tool_call_id!r}"
        )
    _validate_code_point_length(
        "sourceResolverToolCallId",
        source_resolver_tool_call_id,
        _MAX_SOURCE_RESOLVER_CODE_POINTS,
    )


def _validated_input_refs(input_refs: Sequence[str]) -> List[str]:
    refs = list(input_refs)
    if len(refs) > _MAX_INPUT_REFS:
        raise ValueError(
            f"input_refs must have at most {_MAX_INPUT_REFS} entries, got {len(refs)}"
        )
    for i, ref in enumerate(refs):
        if not isinstance(ref, str):
            raise ValueError(f"input_refs[{i}] must be a string, got {type(ref).__name__}")
        if not ref:
            raise ValueError(
                f"input_refs[{i}] must be a non-empty string (frozen schema "
                "minLength 1)"
            )
        _validate_code_point_length(
            f"input_refs[{i}]", ref, _MAX_INPUT_REF_CODE_POINTS
        )
        _validate_byte_length(f"input_refs[{i}]", ref, _MAX_INPUT_REF_BYTES)
    return refs


def _validated_parameters(parameters: Optional[Mapping[str, Any]]) -> dict:
    params = dict(parameters or {})
    if len(params) > _MAX_PARAMETER_ENTRIES:
        raise ValueError(
            f"parameters must have at most {_MAX_PARAMETER_ENTRIES} entries, "
            f"got {len(params)}"
        )
    return params


def _validated_checks(checks: Mapping[str, Any]) -> dict:
    # Strict-bool (codex must-fix b4b48852): the previous ``bool(v)``
    # coercion turned any truthy value — e.g. the string "false" — into True.
    # Only real booleans are accepted; anything else fails closed before emit.
    result = {}
    for k, v in dict(checks).items():
        if not isinstance(v, bool):
            raise ValueError(
                f"checks[{k!r}] must be a real boolean (True/False), got "
                f"{type(v).__name__}"
            )
        result[str(k)] = v
    if len(result) > _MAX_CHECK_ENTRIES:
        raise ValueError(
            f"checks must have at most {_MAX_CHECK_ENTRIES} entries, "
            f"got {len(result)}"
        )
    return result


def report(
    result: FinanceMetricResult,
    *,
    input_refs: Sequence[str] = (),
    source_resolver_tool_call_id: Optional[str] = None,
) -> str:
    """Emit a library-method record line for ``result`` and return it.

    The method triple is auto-filled from the in-package static method specs
    keyed by ``result.method_id``; callers cannot override it. Evidence is
    always ``LIBRARY_CALL_DECLARED``.

    Raises:
        TypeError: if result is not a FinanceMetricResult.
        ValueError: on non-finite value, empty/over-long unit, empty source
            association, or any field exceeding the pre-emit v1 schema limits.
        RuntimeError: if the method triple is not in the in-package specs, or
            the runtime environment file is unavailable.
    """
    if not isinstance(result, FinanceMetricResult):
        raise TypeError(f"result must be a FinanceMetricResult, got {type(result).__name__}")
    if not isinstance(result.value, (int, float)) or isinstance(result.value, bool):
        raise ValueError(f"value must be a number, got {type(result.value).__name__}")
    if not check_finite([float(result.value)]):
        raise ValueError(f"value must be finite, got {result.value!r}")
    if not check_unit(result.unit):
        raise ValueError(f"unit must be a non-empty string, got {result.unit!r}")
    # All v1 schema bounds are enforced BEFORE anything is emitted: a single
    # schema-invalid record would make the whole batch unpresentable on the
    # Java side (contract §7 step 6, §9 failure matrix). The code-point cap
    # mirrors the frozen schema maxLength; the byte limit stays as the
    # additional stricter B-gate layer.
    _validate_code_point_length("unit", result.unit, _MAX_UNIT_CODE_POINTS)
    _validate_byte_length("unit", result.unit, _MAX_UNIT_BYTES)
    _validated_source(source_resolver_tool_call_id)
    parameters = _validated_parameters(result.parameters)
    refs = _validated_input_refs(input_refs)
    checks = _validated_checks(result.checks)
    environment_id = _environment_id()

    spec = _method_specs().get(result.method_id)
    if not isinstance(spec, Mapping) or "methodVersion" not in spec or "specDigest" not in spec:
        raise RuntimeError(
            f"method {result.method_id!r} is not present in the canonical "
            "method specs; report() never hand-fills the triple"
        )
    # The in-package spec itself must pass the SAME E-schema field-table
    # validator as a caller-provided triple before anything is emitted.
    try:
        _validate_method_triple(
            result.method_id, spec["methodVersion"], spec["specDigest"]
        )
    except ValueError as exc:
        raise ValueError(
            f"canonical method spec for {result.method_id!r} violates the "
            f"v1 schema field table (build-artifact drift): {exc}"
        ) from None

    fields: List[Tuple[str, Any]] = [
        ("schemaVersion", SCHEMA_VERSION),
        ("methodId", result.method_id),
        ("methodVersion", spec["methodVersion"]),
        ("specDigest", spec["specDigest"]),
    ]
    if source_resolver_tool_call_id is not None:
        fields.append(("sourceResolverToolCallId", source_resolver_tool_call_id))
    fields.extend(
        [
            ("environmentId", environment_id),
            ("value", float(result.value)),
            ("unit", result.unit),
            ("parameters", parameters),
            ("inputRefs", refs),
            ("checks", checks),
            ("evidence", EVIDENCE_LIBRARY),
        ]
    )
    return _emit(fields)


def report_custom(
    value: float,
    *,
    formula_description: str,
    input_refs: Sequence[str],
    output_unit: str,
    parameters: Optional[Mapping[str, Any]] = None,
    checks: Optional[Mapping[str, Any]] = None,
    source_resolver_tool_call_id: Optional[str] = None,
    method_id: Optional[str] = None,
    method_version: Optional[str] = None,
    spec_digest: Optional[str] = None,
) -> str:
    """Emit a custom-formula record line and return it.

    The Python parameter ``output_unit`` serializes to the record field
    ``unit`` (contract §4.3). Evidence is ``CUSTOM_WITH_CHECKS`` when
    ``checks`` is non-empty, otherwise ``CUSTOM_UNVERIFIED``; providing a
    ``source_resolver_tool_call_id`` — or a method triple — never upgrades
    evidence.

    Method linkage (contract §4.3): a custom record may carry no resolver
    association at all, only ``sourceResolverToolCallId``, or the COMPLETE
    method triple (``method_id`` + ``method_version`` + ``spec_digest``) to
    reference one resolution snapshot exactly. The triple is therefore
    all-or-none: exactly 0 or exactly 3 of the three optional parameters may
    be present; any partial combination raises ValueError and no record is
    emitted. The triple never changes the CUSTOM_* evidence levels, and the
    Java side never guesses a missing partial tuple.

    Raises:
        ValueError: on non-finite value, empty formula_description, empty
            output_unit, a partial method triple, an empty source
            association, or any field exceeding the pre-emit v1 schema limits.
        RuntimeError: if the runtime environment file is unavailable.
    """
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError(f"value must be a number, got {type(value).__name__}")
    if not check_finite([float(value)]):
        raise ValueError(f"value must be finite, got {value!r}")
    if not isinstance(formula_description, str) or not formula_description.strip():
        raise ValueError("formula_description must be a non-empty string")
    _validate_byte_length(
        "formula_description", formula_description, _MAX_FORMULA_DESCRIPTION_BYTES
    )
    if not check_unit(output_unit):
        raise ValueError(f"output_unit must be a non-empty string, got {output_unit!r}")
    _validate_code_point_length("output_unit", output_unit, _MAX_UNIT_CODE_POINTS)
    _validate_byte_length("output_unit", output_unit, _MAX_UNIT_BYTES)

    # ALL-OR-NONE method triple (contract §4.3): a partial tuple cannot be
    # associated, so it is rejected before anything is emitted.
    triple = (method_id, method_version, spec_digest)
    triple_present = [item for item in triple if item is not None]
    has_triple = bool(triple_present)
    if has_triple and len(triple_present) != 3:
        raise ValueError(
            "method_id, method_version and spec_digest must be provided "
            "together (all three) or not at all"
        )
    if has_triple:
        for name, item in (
            ("method_id", method_id),
            ("method_version", method_version),
            ("spec_digest", spec_digest),
        ):
            if not isinstance(item, str) or not item.strip():
                raise ValueError(
                    f"{name} must be a non-empty string when the method "
                    f"triple is provided, got {item!r}"
                )
        # The same E-schema field-table validator that guards the in-package
        # library spec (code-point caps + digest pattern) also guards the
        # caller-provided triple before emit.
        _validate_method_triple(method_id, method_version, spec_digest)

    # Pre-emit v1 schema bounds (contract §7 step 6, §9 failure matrix).
    _validated_source(source_resolver_tool_call_id)
    parameters_dict = _validated_parameters(parameters)
    refs = _validated_input_refs(input_refs)
    checks_dict = _validated_checks(checks or {})
    environment_id = _environment_id()

    evidence = EVIDENCE_CUSTOM_WITH_CHECKS if checks_dict else EVIDENCE_CUSTOM_UNVERIFIED

    fields: List[Tuple[str, Any]] = [("schemaVersion", SCHEMA_VERSION)]
    if has_triple:
        # Field order mirrors the library record (contract §4.3 example):
        # schemaVersion, methodId, methodVersion, specDigest, then source.
        fields.extend(
            [
                ("methodId", method_id),
                ("methodVersion", method_version),
                ("specDigest", spec_digest),
            ]
        )
    if source_resolver_tool_call_id is not None:
        fields.append(("sourceResolverToolCallId", source_resolver_tool_call_id))
    fields.extend(
        [
            ("environmentId", environment_id),
            ("value", float(value)),
            ("unit", output_unit),
            ("parameters", parameters_dict),
            ("inputRefs", refs),
            ("checks", checks_dict),
            ("formulaDescription", formula_description),
            ("evidence", evidence),
        ]
    )
    return _emit(fields)
