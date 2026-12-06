import json
import re

_CLAUDE_TASK_CREATED_RE = re.compile(r"Task\s+#([^\s]+)\s+created", re.IGNORECASE)

def parse_json_object(raw):
    if isinstance(raw, dict):
        return raw
    if isinstance(raw, str):
        s = raw.strip()
        if s.startswith("{"):
            try:
                parsed = json.loads(s)
            except ValueError:
                return None
            if isinstance(parsed, dict):
                return parsed
    return None

def normalize_plan_status(raw):
    if not isinstance(raw, str):
        return "unknown"
    key = raw.strip().lower().replace("-", "_")
    if key in ("pending", "todo", "not_started", "queued"):
        return "pending"
    if key in ("in_progress", "inprogress", "running", "active", "working"):
        return "in_progress"
    if key in ("completed", "done", "finished", "succeeded"):
        return "completed"
    if key == "skipped":
        return "skipped"
    if key in ("failed", "error"):
        return "failed"
    if key in ("cancelled", "canceled", "aborted"):
        return "cancelled"
    return "unknown"

def copy_task_plan(plan):
    if not isinstance(plan, dict):
        return None
    entries = plan.get("entries")
    if not isinstance(entries, list):
        return None
    copied = dict(plan)
    copied["entries"] = [dict(e) for e in entries if isinstance(e, dict)]
    return copied

def build_task_plan(source, entries, turn_ordinal, turn_id="", source_item_id="", explanation="", known_status=True):
    if not isinstance(entries, list) or not entries:
        return None
    clean_entries = []
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        label = entry.get("text")
        if not isinstance(label, str) or not label.strip():
            continue
        row = {
            "text": label.strip(),
            "status": normalize_plan_status(entry.get("status")),
        }
        priority = entry.get("priority")
        if isinstance(priority, str) and priority.strip():
            row["priority"] = priority.strip().lower()
        active_text = entry.get("activeText")
        if isinstance(active_text, str) and active_text.strip():
            row["activeText"] = active_text.strip()
        clean_entries.append(row)
    if not clean_entries:
        return None
    result = {
        "source": str(source or ""),
        "entries": clean_entries,
        "turnOrdinal": int(turn_ordinal) if isinstance(turn_ordinal, int) and turn_ordinal > 0 else 0,
        "knownStatus": bool(known_status),
    }
    if isinstance(explanation, str) and explanation.strip():
        result["explanation"] = explanation.strip()
    if isinstance(turn_id, str) and turn_id:
        result["turnId"] = turn_id
    if isinstance(source_item_id, str) and source_item_id:
        result["sourceItemId"] = source_item_id
    return result

def _parse_entry_list(raw_items, text_keys, require_status=True):
    if not isinstance(raw_items, list):
        return False, None
    entries = []
    for row in raw_items:
        if not isinstance(row, dict):
            return False, None
        label = ""
        for k in text_keys:
            val = row.get(k)
            if isinstance(val, str) and val.strip():
                label = val.strip()
                break
        if not label:
            return False, None
        raw_status = row.get("status")
        if require_status and not isinstance(raw_status, str):
            return False, None
        item = {"text": label, "status": normalize_plan_status(raw_status)}
        priority = row.get("priority")
        if isinstance(priority, str) and priority.strip():
            item["priority"] = priority.strip().lower()
        active_form = row.get("activeForm")
        if isinstance(active_form, str) and active_form.strip():
            item["activeText"] = active_form.strip()
        entries.append(item)
    return True, entries

def parse_acp_plan(update):
    if not isinstance(update, dict):
        return False, None, ""
    raw_entries = update.get("entries")
    ok, entries = _parse_entry_list(raw_entries, ("content", "title", "step"), require_status=False)
    if not ok:
        return False, None, ""
    explanation = update.get("explanation") if isinstance(update.get("explanation"), str) else ""
    return True, entries, explanation

def parse_agy_steps(raw_input):
    data = parse_json_object(raw_input)
    if not isinstance(data, dict) or "steps" not in data:
        return False, None
    return _parse_entry_list(data.get("steps"), ("title", "content", "step"), require_status=True)

def parse_kimi_todo(display, raw_input):
    data = parse_json_object(raw_input)
    is_read = isinstance(data, dict) and "todos" not in data
    if isinstance(display, dict) and display.get("kind") == "todo_list" and isinstance(display.get("items"), list):
        ok, entries = _parse_entry_list(display.get("items"), ("title", "content"), require_status=True)
        if ok:
            return True, entries, is_read
    if isinstance(data, dict):
        if "todos" not in data:
            return True, None, True
        ok, entries = _parse_entry_list(data.get("todos"), ("title", "content"), require_status=True)
        if ok:
            return True, entries, False
    return False, None, False

def parse_kimi_store_todos(raw_items):
    return _parse_entry_list(raw_items, ("title", "content"), require_status=True)

def parse_todo_write(raw_input, allow_description=False, existing_entries=None):
    data = parse_json_object(raw_input)
    if not isinstance(data, dict) or "todos" not in data:
        return False, None
    keys = ("content", "title", "description") if allow_description else ("content", "title")
    ok, entries = _parse_entry_list(data.get("todos"), keys, require_status=True)
    if not ok:
        return False, None
    if data.get("merge") is True and isinstance(existing_entries, list) and existing_entries:
        merged = [dict(e) for e in existing_entries if isinstance(e, dict) and isinstance(e.get("text"), str)]
        index_by_text = {e["text"]: i for i, e in enumerate(merged)}
        for entry in entries:
            idx = index_by_text.get(entry["text"])
            if idx is not None:
                merged[idx] = entry
            else:
                index_by_text[entry["text"]] = len(merged)
                merged.append(entry)
        return True, merged
    return True, entries

def new_claude_task_state():
    return {"tasks": {}, "seq": 0, "tool_to_id": {}}

def apply_claude_task_tool(state, tool_name, raw_input, tool_use_id=""):
    data = parse_json_object(raw_input)
    if not isinstance(data, dict):
        return False
    if tool_name == "TaskCreate":
        subject = data.get("subject")
        if not isinstance(subject, str) or not subject.strip():
            return False
        active_form = data.get("activeForm") if isinstance(data.get("activeForm"), str) else ""
        if tool_use_id and tool_use_id in state["tool_to_id"]:
            tid = state["tool_to_id"][tool_use_id]
        else:
            state["seq"] += 1
            tid = str(state["seq"])
            while tid in state["tasks"]:
                state["seq"] += 1
                tid = str(state["seq"])
            if tool_use_id:
                state["tool_to_id"][tool_use_id] = tid
        prev = state["tasks"].get(tid, {})
        state["tasks"][tid] = {
            "text": subject.strip(),
            "status": prev.get("status", "pending"),
            **({"activeText": active_form.strip()} if active_form.strip() else {}),
        }
        return True
    if tool_name == "TaskUpdate":
        raw_id = data.get("taskId")
        if raw_id is None or (isinstance(raw_id, str) and not raw_id.strip()):
            return False
        tid = str(raw_id).strip()
        raw_status = data.get("status")
        if isinstance(raw_status, str) and raw_status.strip().lower() == "deleted":
            state["tasks"].pop(tid, None)
            return True
        prev = state["tasks"].get(tid)
        subject = data.get("subject")
        active_form = data.get("activeForm")
        if prev is None:
            if not isinstance(subject, str) or not subject.strip():
                return False
            prev = {"text": subject.strip(), "status": "pending"}
        updated = dict(prev)
        if isinstance(subject, str) and subject.strip():
            updated["text"] = subject.strip()
        if isinstance(raw_status, str) and raw_status.strip():
            updated["status"] = normalize_plan_status(raw_status)
        if isinstance(active_form, str) and active_form.strip():
            updated["activeText"] = active_form.strip()
        state["tasks"][tid] = updated
        return True
    return False

def rebind_claude_task_result(state, tool_use_id, outcome_text):
    if not tool_use_id or tool_use_id not in state["tool_to_id"] or not isinstance(outcome_text, str):
        return False
    match = _CLAUDE_TASK_CREATED_RE.search(outcome_text)
    if not match:
        return False
    native_id = match.group(1).strip()
    old_id = state["tool_to_id"][tool_use_id]
    if not native_id or native_id == old_id or old_id not in state["tasks"]:
        return False
    reordered = {}
    for k, v in state["tasks"].items():
        if k == old_id:
            reordered[native_id] = v
        elif k != native_id:
            reordered[k] = v
    state["tasks"] = reordered
    state["tool_to_id"][tool_use_id] = native_id
    return True

def claude_tasks_to_entries(state):
    return [dict(v) for v in state["tasks"].values()]
