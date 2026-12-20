import csv
import io
import json
import datetime
from pathlib import Path
from typing import Dict, Any, List, Optional

from .config import DATA_DIR

REPORTS_DIR = DATA_DIR / "reports"
REPORTS_DIR.mkdir(parents=True, exist_ok=True)


def get_reports_dir() -> Path:
    from . import config
    rdir = config.DATA_DIR / "reports"
    rdir.mkdir(parents=True, exist_ok=True)
    return rdir


def make_session_id() -> str:
    return "session_" + datetime.datetime.now().strftime("%Y-%m-%d_%H%M%S")


def _safe_id(session_id: str) -> str:
    clean = "".join(c for c in str(session_id or "") if c.isalnum() or c in ("-", "_"))
    return clean or make_session_id()


def write_session_report(session_id: str, tasks: List[Dict[str, Any]]) -> Dict[str, Any]:
    """Writes .json, .csv, and .txt summary reports for one upload session."""
    sid = _safe_id(session_id)
    rdir = get_reports_dir()

    counts = {
        "total": len(tasks),
        "completed": 0,
        "failed": 0,
        "cancelled": 0,
        "paused": 0,
        "active": 0,
        "total_retries": 0,
        "bytes_total": 0,
        "bytes_completed": 0,
    }
    ordered = sorted(tasks, key=lambda t: (int(t.get("sequence_order") or 0), int(t.get("id") or 0)))
    target_chats = []
    for t in ordered:
        st = t.get("status", "")
        sz = int(t.get("file_size") or 0)
        counts["bytes_total"] += sz
        counts["total_retries"] += int(t.get("retry_count") or 0)
        if st == "completed":
            counts["completed"] += 1
            counts["bytes_completed"] += sz
        elif st == "failed":
            counts["failed"] += 1
        elif st == "cancelled":
            counts["cancelled"] += 1
        elif st == "paused":
            counts["paused"] += 1
        else:
            counts["active"] += 1
        tc = t.get("chat_title") or t.get("target_chat") or ""
        if tc and tc not in target_chats:
            target_chats.append(tc)

    generated_at = datetime.datetime.now(datetime.timezone.utc).isoformat()
    payload = {
        "session_id": sid,
        "generated_at": generated_at,
        "destinations": target_chats,
        "summary": counts,
        "items": [
            {
                "id": t.get("id"),
                "sequence_order": t.get("sequence_order") or 0,
                "file_name": t.get("file_name"),
                "file_size": t.get("file_size"),
                "status": t.get("status"),
                "retry_count": t.get("retry_count") or 0,
                "message_id": t.get("message_id"),
                "target_chat": t.get("chat_title") or t.get("target_chat") or "",
                "created_at": t.get("created_at"),
                "completed_at": t.get("completed_at"),
                "error_message": t.get("error_message") or "",
            }
            for t in ordered
        ],
    }

    json_path = rdir / f"{sid}.json"
    csv_path = rdir / f"{sid}.csv"
    txt_path = rdir / f"{sid}.txt"

    json_path.write_text(json.dumps(payload, indent=2), encoding="utf-8")

    buf = io.StringIO()
    writer = csv.writer(buf)
    writer.writerow([
        "Seq", "Task ID", "File Name", "Size (Bytes)", "Status",
        "Retries", "Telegram Msg ID", "Destination", "Created At", "Completed At", "Error"
    ])
    for item in payload["items"]:
        writer.writerow([
            item["sequence_order"],
            item["id"],
            item["file_name"],
            item["file_size"],
            item["status"],
            item["retry_count"],
            item["message_id"] or "",
            item["target_chat"],
            item["created_at"] or "",
            item["completed_at"] or "",
            item["error_message"],
        ])
    csv_path.write_text(buf.getvalue(), encoding="utf-8")

    lines = [
        f"Telegram Media Uploader — Session Report ({sid})",
        f"Generated: {generated_at}",
        f"Destination(s): {', '.join(target_chats) if target_chats else 'N/A'}",
        (
            f"Summary: {counts['completed']} completed | {counts['failed']} failed | "
            f"{counts['cancelled']} cancelled | {counts['paused']} paused | "
            f"{counts['active']} active | {counts['total_retries']} total retries"
        ),
        "-" * 72,
    ]
    for item in payload["items"]:
        err = f" | Error: {item['error_message']}" if item["error_message"] else ""
        msg = f" | Msg #{item['message_id']}" if item["message_id"] else ""
        lines.append(
            f"#{item['sequence_order'] or item['id']} [{str(item['status']).upper()}] "
            f"{item['file_name']} ({item['file_size']} B) | retries={item['retry_count']}{msg}{err}"
        )
    txt_path.write_text("\n".join(lines) + "\n", encoding="utf-8")

    return {
        "session_id": sid,
        "summary": counts,
        "generated_at": generated_at,
        "files": [json_path.name, csv_path.name, txt_path.name],
    }


def list_reports() -> List[Dict[str, Any]]:
    rdir = get_reports_dir()
    grouped: Dict[str, Dict[str, Any]] = {}
    for fp in sorted(rdir.glob("session_*.*"), reverse=True):
        if fp.suffix not in (".json", ".csv", ".txt"):
            continue
        sid = fp.stem
        entry = grouped.setdefault(sid, {
            "session_id": sid,
            "updated_at": fp.stat().st_mtime,
            "files": {},
            "summary": None,
        })
        entry["updated_at"] = max(entry["updated_at"], fp.stat().st_mtime)
        entry["files"][fp.suffix.lstrip(".")] = fp.name
        if fp.suffix == ".json":
            try:
                data = json.loads(fp.read_text(encoding="utf-8"))
                entry["summary"] = data.get("summary")
                entry["generated_at"] = data.get("generated_at")
                entry["destinations"] = data.get("destinations") or []
            except Exception:
                pass
    return sorted(grouped.values(), key=lambda x: x["updated_at"], reverse=True)


def resolve_report_file(filename: str) -> Optional[Path]:
    """Safely resolves a report file strictly inside REPORTS_DIR."""
    if not filename or "/" in filename or "\\" in filename or ".." in filename:
        return None
    rdir = get_reports_dir().resolve()
    candidate = (rdir / filename).resolve()
    if not candidate.is_relative_to(rdir) or not candidate.is_file():
        return None
    if candidate.suffix not in (".json", ".csv", ".txt"):
        return None
    return candidate
