# Adapted from usage formats documented by junhoyeo/tokscale (MIT, see TOKSCALE-LICENSE.txt) and MoonshotAI/kimi-cli (Apache-2.0).
from __future__ import annotations

import bisect
import os
import re
from pathlib import Path
from typing import Any

from .. import common
from ..cache import _USAGE_TOKEN_FIELDS
from ..common import _db_fingerprint_sig, _normalize_model_id, _safe_stat_sig

AGY_MODEL_ENUM: dict[int, str] = {
    246: "gemini-2.5-pro",
    281: "claude-sonnet-4",
    282: "claude-sonnet-4",
    290: "claude-opus-4",
    291: "claude-opus-4",
    312: "gemini-2.5-flash",
    313: "gemini-2.5-flash-thinking",
    329: "gemini-2.5-flash-thinking",
    330: "gemini-2.5-flash-lite",
    333: "claude-sonnet-4-5",
    334: "claude-sonnet-4-5",
    340: "claude-haiku-4-5",
    341: "claude-haiku-4-5",
    342: "gpt-oss-120b",
    1016: "gemini-3.1-pro",
    1018: "gemini-3-flash-preview",
    1020: "claude-haiku-4-5",
    1026: "claude-opus-4-6",
    1027: "claude-opus-4-6",
    1028: "claude-sonnet-4-6",
    1030: "claude-opus-4-7",
    1035: "claude-sonnet-4-6",
    1036: "gemini-3.1-pro",
    1037: "gemini-3.1-pro",
    1047: "gemini-3-flash-preview",
    1050: "gemini-3.1-flash-lite",
    1071: "gemini-3.6-flash",
    1072: "gemini-3.6-flash",
    1073: "gemini-3.6-flash",
    1084: "gemini-3-flash-preview",
    1298: "gemini-3.7-flash",
    1299: "gemini-3.7-flash",
    1300: "gemini-3.7-flash",
    1318: "gemini-3.8-flash",
    1319: "gemini-3.8-flash",
    1320: "gemini-3.8-flash",
    1322: "gemini-3.8-flash-tiered",
    1400: "claude-opus-5-5",
    1401: "claude-opus-5-5",
    1402: "claude-opus-5-5",
    1403: "claude-sonnet-5-5",
    1404: "claude-sonnet-5-5",
    1405: "claude-sonnet-5-5",
    1417: "gemini-4-argon",
    1418: "gemini-4-argon",
    1419: "gemini-4-argon",
    1427: "gemini-4-carbon",
    1437: "gemini-4-carbon",
    1438: "gemini-4-carbon",
    1461: "gemini-4-hydrogen",
    1462: "gemini-4-hydrogen",
    1463: "gemini-4-hydrogen",
    1464: "gemini-4-hydrogen",
    1525: "gemini-4-hydrogen",
    1526: "gemini-4-hydrogen",
    1528: "gemini-4-hydrogen",
    1532: "gemini-4-neon",
    1535: "gemini-4-neon",
    1537: "gemini-4-neon",
    1556: "gemini-helium",
    1557: "gemini-helium",
    1558: "gemini-helium",
    1559: "gemini-helium",
    1667: "gemini-4-carbon",
    1669: "gemini-4-hydrogen",
    2006: "gemini-2.5-pro",
    2007: "gemini-2.5-flash",
    2018: "gemini-3-pro",
    2019: "gemini-3-flash",
    2020: "gemini-3.1-pro",
}


AGY_ORCHESTRATOR_ENUMS: frozenset[int] = frozenset({1537, 1667})


AGY_WORKER_ENUMS: frozenset[int] = frozenset({1669})


AGY_ROLE_WRAPPER_ENUMS: frozenset[int] = AGY_ORCHESTRATOR_ENUMS | AGY_WORKER_ENUMS


AGY_CANONICAL_MODELS: dict[str, str] = {
    "gemini-pro-orchestrator": "gemini-4-carbon",
    "gemini-pro-orchestrator-carbon": "gemini-4-carbon",
    "gemini-pro-orchestrator-neon": "gemini-4-neon",
    "gemini-pro-orchestrator-argon": "gemini-4-argon",
    "gemini-flash-worker-agy": "gemini-4-hydrogen",
}


_PB_VARINT, _PB_FIXED64, _PB_LEN, _PB_FIXED32 = 0, 1, 2, 5


def _pb_uvarint(buf: bytes, pos: int) -> tuple[int | None, int]:
    value = 0
    for shift in range(0, 64, 7):
        if pos >= len(buf):
            return None, pos
        byte = buf[pos]
        pos += 1
        value |= (byte & 0x7F) << shift
        if byte < 0x80:
            return value, pos
    return None, pos


def _pb_walk(buf: bytes):
    pos, end = 0, len(buf)
    while pos < end:
        key, pos = _pb_uvarint(buf, pos)
        if key is None or key >> 3 == 0:
            return
        field, wire = key >> 3, key & 7
        if wire == _PB_VARINT:
            val, pos = _pb_uvarint(buf, pos)
            if val is None:
                return
            yield field, wire, val
            continue
        if wire == _PB_LEN:
            size, pos = _pb_uvarint(buf, pos)
            if size is None:
                return
        elif wire == _PB_FIXED64:
            size = 8
        elif wire == _PB_FIXED32:
            size = 4
        else:
            return
        if pos + size > end:
            return
        yield field, wire, buf[pos : pos + size]
        pos += size


class _PbMsg:

    __slots__ = ("fields",)

    def __init__(self, buf: bytes | None = None):
        self.fields: dict[int, list[int | bytes]] = {}
        if buf:
            for field, wire, val in _pb_walk(buf):
                if wire in (_PB_VARINT, _PB_LEN):
                    self.fields.setdefault(field, []).append(val)

    def __contains__(self, field: int) -> bool:
        return field in self.fields

    def __bool__(self) -> bool:
        return bool(self.fields)

    def _first(self, field: int) -> int | bytes | None:
        vals = self.fields.get(field)
        return vals[0] if vals else None

    def num(self, field: int) -> int:
        val = self._first(field)
        return val if isinstance(val, int) else 0

    def blob(self, field: int) -> bytes | None:
        val = self._first(field)
        return val if isinstance(val, bytes) else None

    def blobs(self, field: int) -> list[bytes]:
        return [v for v in self.fields.get(field, ()) if isinstance(v, bytes)]

    def sub(self, field: int) -> "_PbMsg":
        return _PbMsg(self.blob(field))

    def text(self, field: int) -> str:
        val = self.blob(field)
        if val is None:
            return ""
        try:
            return val.decode("utf-8").strip()
        except UnicodeDecodeError:
            return ""

    def epoch_ms(self) -> int | None:
        seconds = self.num(1)
        if 1_600_000_000 <= seconds <= 4_102_444_800:
            return seconds * 1000 + self.num(2) // 1_000_000
        return None


def _db_blob(value: Any) -> bytes:
    return value if isinstance(value, bytes) else bytes(value)


_AGY_UNKNOWN = "antigravity-unknown"


_AGY_PLACEHOLDER_MODELS = frozenset({"", "unknown", _AGY_UNKNOWN, "orchestrator", "gemini-flash"})


_AGY_ORCHESTRATOR_SHORT_MODELS = {
    "neon": "gemini-4-neon",
    "carbon": "gemini-4-carbon",
    "argon": "gemini-4-argon",
    "helium": "gemini-helium",
    "hydrogen": "gemini-4-hydrogen",
}


_AGY_ORCHESTRATOR_LABEL_RE = re.compile(
    r"^orchestrator\s*(?:\(([^)]+)\)|[·:\-/]\s*(.+))$",
    re.IGNORECASE,
)


_AGY_LABEL_EFFORT_TAIL_RE = re.compile(
    r"(?:\s*[·:\-/]\s*|\s+)(?:extra\s+high|xhigh|extra|high|medium|low|max|thinking|planner|executor|worker)\s*$",
    re.IGNORECASE,
)


_CLAUDE_FAMILIES = frozenset({"sonnet", "opus", "haiku"})


def _agy_is_role_wrapper(name: str, label: str = "", enum_id: int = 0) -> bool:
    low_name = name.strip().lower()
    low_label = label.strip().lower()
    return (
        low_name.startswith(("gemini-pro-orchestrator", "gemini-flash-worker", "orchestrator"))
        or low_label.startswith("orchestrator")
        or "(orchestrator)" in low_label
        or enum_id in AGY_ROLE_WRAPPER_ENUMS
    )


def _agy_label_slug(label: str) -> str:
    words = [w for w in re.sub(r"\s*\([^)]*\)\s*$", "", label.lower()).split(" ") if w]
    if not words:
        return ""
    if words[0] in _CLAUDE_FAMILIES and len(words) >= 2:
        words = ["claude", *words]
    if words[0] != "claude" or len(words) < 2:
        return "-".join(words)
    if len(words) >= 3 and re.fullmatch(r"\d+(?:\.\d+)?", words[1]) and words[2] in _CLAUDE_FAMILIES:
        words[1], words[2] = words[2], words[1]
    return "-".join(words).replace(".", "-")


def _agy_extract_orchestrator_label_model(folded: str) -> str:
    match = _AGY_ORCHESTRATOR_LABEL_RE.match(folded)
    if not match:
        return ""
    inner = " ".join((match.group(1) or match.group(2) or "").strip().lower().split())
    while inner:
        trimmed = _AGY_LABEL_EFFORT_TAIL_RE.sub("", inner).strip()
        if trimmed == inner or not trimmed:
            break
        inner = trimmed
    if not inner:
        return ""
    if inner in _AGY_ORCHESTRATOR_SHORT_MODELS:
        return _AGY_ORCHESTRATOR_SHORT_MODELS[inner]
    slug = _agy_label_slug(inner)
    if not slug:
        return ""
    norm = _normalize_model_id(slug)
    return AGY_CANONICAL_MODELS.get(norm, norm)


def _agy_model_name(
    name: str,
    enum_id: int,
    is_ui_label: bool = False,
    enum_map: dict[int, str] | None = None,
) -> str:
    lookup_map = enum_map if enum_map is not None else AGY_MODEL_ENUM
    raw = name.strip()
    if not raw:
        return lookup_map.get(enum_id) or (f"antigravity-model-{enum_id}" if enum_id > 0 else "")
    folded = " ".join(raw.lower().split())
    orch_label = _agy_extract_orchestrator_label_model(folded)
    if orch_label:
        return orch_label
    if enum_id == 1669 and folded == "gemini flash":
        return "gemini-4-hydrogen"
    is_machine_id = not is_ui_label and " " not in raw and "(" not in raw
    norm = _normalize_model_id(raw if is_machine_id else _agy_label_slug(raw))
    return AGY_CANONICAL_MODELS.get(norm, norm)


def _agy_usage_list(msg: _PbMsg, primary: int, retries: int) -> list[_PbMsg]:
    found = []
    first = msg.blob(primary)
    if first is not None:
        found.append(_PbMsg(first))
    for retry in msg.blobs(retries):
        attempt = _PbMsg(retry).blob(2)
        if attempt is not None:
            found.append(_PbMsg(attempt))
    return found


def _agy_usage_tokens(usage: _PbMsg) -> dict[str, int] | None:
    thinking, response = usage.num(9), usage.num(10)
    split = thinking > 0 or response > 0
    tokens = {
        "uncachedInputTokens": usage.num(2),
        "cachedInputTokens": usage.num(5),
        "cacheCreationTokens": usage.num(4),
        "outputTokens": response if split else usage.num(3),
        "reasoningTokens": thinking if split else 0,
    }
    return tokens if sum(tokens.values()) > 0 else None


def _agy_usage_keys(usage: _PbMsg) -> list[str]:
    return [f"{field}:{usage.text(field)}" for field in (11, 12, 7) if usage.text(field)]


def _agy_usage_submodel(
    base: str,
    usage: _PbMsg,
    orchestrated: bool,
    outer_enum: int = 0,
    enum_map: dict[int, str] | None = None,
) -> str:
    enum_id = usage.num(1)
    lookup_map = enum_map if enum_map is not None else AGY_MODEL_ENUM
    sub = lookup_map.get(enum_id, "")
    if not sub:
        return ""
    if base in _AGY_PLACEHOLDER_MODELS:
        return sub
    if orchestrated and enum_id != outer_enum and enum_id not in AGY_ORCHESTRATOR_ENUMS:
        return sub
    return ""


def _agy_is_concrete(model: str) -> bool:
    return bool(model) and model.lower() != "gemini-default"


class _AgyTimeline:

    __slots__ = ("by_step", "by_response", "by_generation")

    def __init__(self):
        self.by_step: dict[int, int] = {}
        self.by_response: dict[str, int] = {}
        self.by_generation: dict[int, int] = {}

    def lookup(self, direct: int | None, step: int | None, response_id: str, gen_idx: int) -> int | None:
        return (
            direct
            or (self.by_step.get(step) if step is not None else None)
            or (self.by_response.get(response_id) if response_id else None)
            or self.by_generation.get(gen_idx)
        )


def _agy_scan_steps(con, timeline: _AgyTimeline) -> tuple[list[tuple], str]:
    cols = {r[1] for r in con.execute("PRAGMA table_info(steps)")}
    type_col = "step_type" if "step_type" in cols else "0"
    rows: list[tuple] = []
    latest = ""
    for idx, step_type, blob in con.execute(
        f"SELECT idx, {type_col}, metadata FROM steps WHERE metadata IS NOT NULL ORDER BY idx"
    ):
        if not isinstance(idx, int):
            continue
        step = _PbMsg(_db_blob(blob))
        at = step.sub(8).epoch_ms() or step.sub(1).epoch_ms()
        link = step.sub(20)
        gen_idx = link.num(3) if 3 in link else None
        if at is not None:
            timeline.by_step[idx] = at
            if step_type == 15 or 9 in step:
                rid = step.sub(9).text(11)
                if rid:
                    timeline.by_response.setdefault(rid, at)
            if gen_idx is not None:
                timeline.by_generation.setdefault(gen_idx, at)
        model_msg = step.sub(24)
        name = model_msg.text(12) or model_msg.text(8)
        enum_id = model_msg.num(1)
        model = _agy_model_name(name, enum_id)
        if model and model != _AGY_UNKNOWN:
            latest = _normalize_model_id(model)
        usages = _agy_usage_list(step, 9, 28)
        if usages:
            orchestrated = _agy_is_role_wrapper(name, "", enum_id)
            rows.append((idx, model, orchestrated, enum_id, at, gen_idx, usages))
    return rows, latest


def _agy_scan_generations(con) -> tuple[list[dict[str, Any]], int, int, str]:
    gens: list[dict[str, Any]] = []
    in_use = capacity = 0
    latest = ""
    for idx, blob in con.execute("SELECT idx, data FROM gen_metadata WHERE data IS NOT NULL ORDER BY idx"):
        if not isinstance(idx, int):
            continue
        root = _PbMsg(_db_blob(blob))
        if root.blob(1) is None:
            continue
        chat = root.sub(1)
        timing = chat.sub(9)
        window = timing.sub(10)
        if window:
            in_use = window.num(1) or in_use
            capacity = window.num(4) or capacity
        response_model = chat.text(19)
        label = chat.text(21)
        enum_id = chat.num(3)
        usages = _agy_usage_list(chat, 4, 17)
        if (
            enum_id == 1669
            and label.lower() == "gemini flash"
            and all(u.num(1) in (0, 1669) for u in usages)
        ):
            label = "Gemini 4 Hydrogen (Orchestrator)"
        if not usages:
            model = _agy_model_name(response_model or label, enum_id, is_ui_label=bool(label and not response_model))
            if model and model != _AGY_UNKNOWN:
                latest = model
            continue
        gens.append({
            "idx": idx,
            "step": root.num(2) if 2 in root else None,
            "responseModel": response_model,
            "label": label,
            "enum": enum_id,
            "at": timing.sub(4).epoch_ms(),
            "usages": usages,
        })
    return gens, in_use, capacity, latest


def _agy_session_enum_map(gens: list[dict[str, Any]]) -> dict[int, str]:
    learned = dict(AGY_MODEL_ENUM)
    for g in gens:
        eid = g["enum"]
        if not eid or eid in learned or eid in AGY_ROLE_WRAPPER_ENUMS:
            continue
        rm, lbl = g["responseModel"], g["label"]
        if _agy_is_role_wrapper(rm, lbl, eid):
            continue
        candidate = ""
        if _agy_is_concrete(rm):
            candidate = _agy_model_name(rm, 0)
        elif lbl:
            candidate = _agy_model_name(lbl, 0, is_ui_label=True)
        if candidate and candidate not in _AGY_PLACEHOLDER_MODELS and not candidate.startswith("antigravity-model-"):
            learned[eid] = candidate
    return learned


def _agy_label_models(gens: list[dict[str, Any]]) -> tuple[dict[str, str | None], str | None]:
    by_label: dict[str, str | None] = {}
    concrete: set[str] = set()
    unlabelled = False
    for g in gens:
        if not _agy_is_concrete(g["responseModel"]) or _agy_is_role_wrapper(g["responseModel"], "", g["enum"]):
            continue
        model = _agy_model_name(g["responseModel"], 0)
        concrete.add(model)
        if not g["label"]:
            unlabelled = True
        elif by_label.setdefault(g["label"], model) != model:
            by_label[g["label"]] = None
    sole = next(iter(concrete)) if len(concrete) == 1 and not unlabelled else None
    return by_label, sole


def _agy_generation_model(
    g: dict[str, Any],
    by_label: dict[str, str | None],
    sole: str | None,
    enum_map: dict[int, str] | None = None,
) -> tuple[str, int]:
    response_model, label, enum_id = g["responseModel"], g["label"], g["enum"]
    if _agy_is_concrete(response_model):
        if _agy_is_role_wrapper(response_model, "", enum_id) and label:
            label_model = _agy_model_name(label, 0, is_ui_label=True, enum_map=enum_map)
            if label_model and label_model not in _AGY_PLACEHOLDER_MODELS and not label_model.startswith("antigravity-model-"):
                return label_model, 3
        return _agy_model_name(response_model, enum_id, enum_map=enum_map), 3
    if label:
        mapped = by_label.get(label) or sole
        if mapped:
            return mapped, 3
        return _agy_model_name(label, enum_id, is_ui_label=True, enum_map=enum_map), 2
    if response_model:
        return _agy_model_name(response_model, enum_id, enum_map=enum_map), 1
    model = _agy_model_name("", enum_id, enum_map=enum_map) or _AGY_UNKNOWN
    return model, 0 if model == _AGY_UNKNOWN else 1


def _agy_merge_candidates(cands: list[dict[str, Any]]) -> list[dict[str, Any]]:
    parent = list(range(len(cands)))

    def root_of(i: int) -> int:
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    owner: dict[str, int] = {}
    for i, cand in enumerate(cands):
        for key in cand["keys"]:
            j = owner.setdefault(key, i)
            a, b = root_of(i), root_of(j)
            if a != b:
                parent[max(a, b)] = min(a, b)

    merged: dict[int, dict[str, Any]] = {}
    for i, cand in enumerate(cands):
        acc = merged.setdefault(root_of(i), cand)
        if acc is cand:
            continue
        if cand["confidence"] > acc["confidence"]:
            acc["model"], acc["confidence"] = cand["model"], cand["confidence"]
        if not acc["uiLabel"] and cand["uiLabel"]:
            acc["uiLabel"] = cand["uiLabel"]
        if cand["anchor"] > acc["anchor"]:
            acc["timestampMs"], acc["anchor"] = cand["timestampMs"], cand["anchor"]
        for field in _USAGE_TOKEN_FIELDS:
            acc[field] = max(acc[field], cand[field])

    out = []
    for acc in merged.values():
        out.append({
            "cli": "Antigravity",
            "model": acc["model"],
            "uiLabel": acc["uiLabel"],
            "timestampMs": acc["timestampMs"],
            **{field: acc[field] for field in _USAGE_TOKEN_FIELDS},
            "reportedCostUsd": None,
        })
    return out


def _extract_agy_db_session_checked(
    db_path: Path,
    fallback_ts: int = 0,
) -> tuple[list[dict[str, Any]], int, int, str, bool]:
    cands: list[dict[str, Any]] = []
    in_use = capacity = 0
    latest = ""
    scan_ok = False
    session_ms: int | None = None

    def add(model: str, confidence: int, label: str | None, at: int | None, tokens: dict[str, int], keys: list[str]) -> None:
        anchor = 2 if at is not None else (1 if session_ms is not None else 0)
        cands.append({
            "model": model,
            "confidence": confidence,
            "uiLabel": label,
            "timestampMs": at or session_ms or fallback_ts,
            "anchor": anchor,
            **tokens,
            "keys": keys,
        })

    try:
        with common._open_readonly_sqlite(db_path, timeout=2.0) as con:
            tables = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")}
            if "trajectory_metadata_blob" in tables:
                for (blob,) in con.execute("SELECT data FROM trajectory_metadata_blob WHERE data IS NOT NULL"):
                    session_ms = _PbMsg(_db_blob(blob)).sub(2).epoch_ms()
                    if session_ms is not None:
                        break

            timeline = _AgyTimeline()
            step_rows: list[tuple] = []
            if "steps" in tables:
                step_rows, latest = _agy_scan_steps(con, timeline)

            gens: list[dict[str, Any]] = []
            if "gen_metadata" in tables:
                gens, in_use, capacity, gen_latest = _agy_scan_generations(con)
                latest = gen_latest or latest

            enum_map = _agy_session_enum_map(gens)
            model_by_gen: dict[int, str] = {}
            model_by_step: dict[int, str] = {}
            by_label, sole = _agy_label_models(gens)
            for pos, g in enumerate(gens):
                model, confidence = _agy_generation_model(g, by_label, sole, enum_map=enum_map)
                if model and model != _AGY_UNKNOWN:
                    latest = model
                    model_by_gen[g["idx"]] = model
                    if g["step"] is not None:
                        model_by_step[g["step"]] = model
                orchestrated = _agy_is_role_wrapper(g["responseModel"], g["label"], g["enum"])
                for u_pos, usage in enumerate(g["usages"]):
                    tokens = _agy_usage_tokens(usage)
                    if tokens is None:
                        continue
                    sub = _agy_usage_submodel(model, usage, orchestrated, outer_enum=g["enum"], enum_map=enum_map)
                    at = timeline.lookup(g["at"], g["step"], usage.text(11), g["idx"])
                    add(
                        sub or model or _AGY_UNKNOWN,
                        max(confidence, 2) if sub else confidence,
                        g["label"] or None,
                        at,
                        tokens,
                        _agy_usage_keys(usage) or [f"{db_path.stem}:gen:{pos}:{u_pos}"],
                    )

            linked_steps = sorted(model_by_step)
            for pos, (step_idx, step_model, orchestrated, step_enum, at, gen_idx, usages) in enumerate(step_rows):
                for u_pos, usage in enumerate(usages):
                    tokens = _agy_usage_tokens(usage)
                    if tokens is None:
                        continue
                    keys = _agy_usage_keys(usage)
                    if gens and not keys:
                        continue
                    model = _agy_usage_submodel(
                        step_model or "",
                        usage,
                        orchestrated,
                        outer_enum=step_enum,
                        enum_map=enum_map,
                    )
                    if not model and step_model not in _AGY_PLACEHOLDER_MODELS:
                        model = step_model
                    explicit = bool(model)
                    if not explicit:
                        prior = bisect.bisect_left(linked_steps, step_idx)
                        model = (
                            (model_by_gen.get(gen_idx, "") if gen_idx is not None else "")
                            or (model_by_step[linked_steps[prior - 1]] if prior else "")
                            or (latest if latest != _AGY_UNKNOWN else "")
                            or _AGY_UNKNOWN
                        )
                    if not gens and model != _AGY_UNKNOWN:
                        latest = model
                    add(model, 1 if explicit else 0, None, at, tokens, keys or [f"{db_path.stem}:step:{pos}:{u_pos}"])
        scan_ok = True
    except Exception:
        scan_ok = False

    return _agy_merge_candidates(cands), in_use, capacity, latest, scan_ok


def _extract_agy_db_session(db_path: Path, fallback_ts: int = 0) -> tuple[list[dict[str, Any]], int, int, str]:
    db_records, in_use, capacity, latest, _ = _extract_agy_db_session_checked(db_path, fallback_ts)
    return db_records, in_use, capacity, latest


def _scan_antigravity(home: Path, cache_files: dict[str, Any], cutoff_ms: int) -> list[dict[str, Any]]:
    conv_dirs = [
        home / ".gemini" / "antigravity-cli" / "conversations",
        home / ".gemini" / "antigravity" / "conversations",
    ]
    dbs: list[Path] = []
    seen_real: set[str] = set()
    for d in conv_dirs:
        if d.is_dir():
            for p in d.glob("*.db"):
                try:
                    rp = os.path.realpath(p)
                    if rp in seen_real:
                        continue
                    seen_real.add(rp)
                    if p.stat().st_mtime_ns // 1_000_000 >= cutoff_ms - 86_400_000:
                        dbs.append(p)
                except OSError:
                    pass

    all_records: list[dict[str, Any]] = []
    for db_path in sorted(dbs):
        db_str = str(db_path)
        db_stat = _safe_stat_sig(db_path)
        sig_body = _db_fingerprint_sig(db_path)
        if db_stat is None or sig_body is None:
            continue
        fallback_ts = db_stat[1] // 1_000_000
        fp_sig = f"v5:{sig_body}"

        cached_entry = cache_files.get(db_str)
        if isinstance(cached_entry, dict) and cached_entry.get("fp_sig") == fp_sig and isinstance(cached_entry.get("records"), list):
            db_records = cached_entry["records"]
        else:
            db_records, _, _, _, scan_ok = _extract_agy_db_session_checked(db_path, fallback_ts)
            if scan_ok:
                cache_files[db_str] = {"fp_sig": fp_sig, "records": db_records}

        for rec in db_records:
            if rec["timestampMs"] >= cutoff_ms:
                all_records.append(rec)

    return all_records
