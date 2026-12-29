import aiosqlite
import datetime
import time
from pathlib import Path
from contextlib import asynccontextmanager
from typing import List, Optional, Dict, Any, Set
from .config import DB_PATH, resolve_uploads_path

_db_initialized = False
_wal_configured = False
_wal_db_path: Optional[Path] = None

@asynccontextmanager
async def get_connection():
    global _db_initialized, _wal_configured, _wal_db_path
    async with aiosqlite.connect(DB_PATH) as conn:
        conn.row_factory = aiosqlite.Row
        await conn.execute("PRAGMA foreign_keys = ON;")
        await conn.execute("PRAGMA synchronous = NORMAL;")
        if not _wal_configured or _wal_db_path != DB_PATH:
            await conn.execute("PRAGMA journal_mode = WAL;")
            _wal_configured = True
            _wal_db_path = DB_PATH
        if not _db_initialized:
            await _create_tables(conn)
            _db_initialized = True
        yield conn

async def _create_tables(conn: aiosqlite.Connection):
    await conn.execute("""
        CREATE TABLE IF NOT EXISTS tasks (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            file_path TEXT NOT NULL,
            file_name TEXT NOT NULL,
            file_size INTEGER NOT NULL,
            file_id INTEGER NOT NULL,
            target_chat TEXT NOT NULL,
            chat_title TEXT,
            caption TEXT,
            media_type TEXT DEFAULT 'auto',
            force_document INTEGER DEFAULT 0,
            chunk_size INTEGER NOT NULL,
            total_parts INTEGER NOT NULL,
            completed_parts INTEGER DEFAULT 0,
            bytes_uploaded INTEGER DEFAULT 0,
            status TEXT DEFAULT 'queued',
            retry_count INTEGER DEFAULT 0,
            max_retries INTEGER DEFAULT 10,
            next_retry_at REAL DEFAULT 0,
            error_message TEXT,
            message_id INTEGER,
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL,
            completed_at TEXT
        );
    """)
    await conn.execute("""
        CREATE TABLE IF NOT EXISTS task_parts (
            task_id INTEGER NOT NULL,
            part_index INTEGER NOT NULL,
            part_size INTEGER NOT NULL,
            uploaded_at REAL NOT NULL,
            PRIMARY KEY (task_id, part_index),
            FOREIGN KEY (task_id) REFERENCES tasks (id) ON DELETE CASCADE
        );
    """)
    await conn.execute("""
        CREATE TABLE IF NOT EXISTS known_dialogs (
            id TEXT PRIMARY KEY,
            title TEXT NOT NULL,
            username TEXT,
            type TEXT DEFAULT 'group',
            migrated_to TEXT,
            hidden INTEGER DEFAULT 0,
            updated_at REAL NOT NULL
        );
    """)
    await conn.execute("""
        CREATE TABLE IF NOT EXISTS synced_files (
            target_chat TEXT NOT NULL,
            file_name TEXT NOT NULL,
            file_size INTEGER NOT NULL,
            original_file_size INTEGER,
            message_id INTEGER,
            completed_at TEXT,
            synced_at REAL NOT NULL,
            PRIMARY KEY (target_chat, file_name, file_size)
        );
    """)
    cursor_tasks = await conn.execute("PRAGMA table_info(tasks);")
    task_cols = {row["name"] for row in await cursor_tasks.fetchall()}
    if "original_file_size" not in task_cols:
        await conn.execute("ALTER TABLE tasks ADD COLUMN original_file_size INTEGER;")
    if "session_id" not in task_cols:
        await conn.execute("ALTER TABLE tasks ADD COLUMN session_id TEXT;")
    if "sequence_order" not in task_cols:
        await conn.execute("ALTER TABLE tasks ADD COLUMN sequence_order INTEGER DEFAULT 0;")
    if "skip_order_hold" not in task_cols:
        await conn.execute("ALTER TABLE tasks ADD COLUMN skip_order_hold INTEGER DEFAULT 0;")
    if "parent_sha256" not in task_cols:
        await conn.execute("ALTER TABLE tasks ADD COLUMN parent_sha256 TEXT DEFAULT '';")
    if "split_total_parts" not in task_cols:
        await conn.execute("ALTER TABLE tasks ADD COLUMN split_total_parts INTEGER DEFAULT 0;")
    if "source_name" not in task_cols:
        await conn.execute("ALTER TABLE tasks ADD COLUMN source_name TEXT DEFAULT '';")
    if "source_size" not in task_cols:
        await conn.execute("ALTER TABLE tasks ADD COLUMN source_size INTEGER DEFAULT 0;")
    cursor = await conn.execute("PRAGMA table_info(known_dialogs);")
    cols = {row["name"] for row in await cursor.fetchall()}
    if "migrated_to" not in cols:
        await conn.execute("ALTER TABLE known_dialogs ADD COLUMN migrated_to TEXT;")
    if "hidden" not in cols:
        await conn.execute("ALTER TABLE known_dialogs ADD COLUMN hidden INTEGER DEFAULT 0;")
    await conn.execute("CREATE INDEX IF NOT EXISTS idx_tasks_status ON tasks(status);")
    await conn.execute("CREATE INDEX IF NOT EXISTS idx_task_parts_task ON task_parts(task_id);")
    await conn.execute("""
        CREATE TABLE IF NOT EXISTS notifications (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            event_type TEXT NOT NULL,
            title TEXT NOT NULL,
            body TEXT NOT NULL,
            level TEXT DEFAULT 'info',
            telegram_sent INTEGER DEFAULT 0,
            is_read INTEGER DEFAULT 0,
            created_at TEXT NOT NULL
        );
    """)
    await conn.execute("CREATE INDEX IF NOT EXISTS idx_notifications_read ON notifications(is_read);")
    await conn.execute("""
        CREATE TABLE IF NOT EXISTS completed_split_sets (
            target_chat TEXT NOT NULL,
            parent_sha256 TEXT NOT NULL,
            source_name TEXT NOT NULL,
            source_size INTEGER NOT NULL,
            total_parts INTEGER NOT NULL,
            first_message_id INTEGER,
            completed_at INTEGER NOT NULL,
            PRIMARY KEY (target_chat, parent_sha256)
        );
    """)
    await conn.commit()

async def init_db():
    """Initializes the database tables and indexes."""
    async with get_connection() as conn:
        await _create_tables(conn)


async def checkpoint_db():
    """Flushes SQLite WAL journal into the main DB file for clean restarts and backups."""
    try:
        async with get_connection() as conn:
            await conn.commit()
            await conn.execute("PRAGMA wal_checkpoint(TRUNCATE);")
    except Exception:
        pass

async def create_task(
    file_path: str,
    file_name: str,
    file_size: int,
    file_id: int,
    target_chat: str,
    chat_title: Optional[str] = None,
    caption: Optional[str] = None,
    media_type: str = "auto",
    force_document: bool = False,
    chunk_size: int = 524288,
    total_parts: int = 1,
    max_retries: int = 10,
    original_file_size: Optional[int] = None,
    session_id: Optional[str] = None,
    sequence_order: int = 0,
) -> int:
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    orig_size = int(original_file_size) if original_file_size else int(file_size)
    async with get_connection() as conn:
        cursor = await conn.execute(
            """
            INSERT INTO tasks (
                file_path, file_name, file_size, original_file_size, file_id,
                target_chat, chat_title, caption, media_type,
                force_document, chunk_size, total_parts,
                completed_parts, bytes_uploaded, status,
                retry_count, max_retries, session_id, sequence_order, skip_order_hold,
                created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, 'queued', 0, ?, ?, ?, 0, ?, ?)
            """,
            (
                file_path, file_name, file_size, orig_size, file_id,
                target_chat, chat_title, caption, media_type,
                1 if force_document else 0, chunk_size, total_parts,
                max_retries, session_id, int(sequence_order or 0), now, now
            )
        )
        task_id = cursor.lastrowid
        await conn.commit()
        return task_id

async def get_task(task_id: int) -> Optional[Dict[str, Any]]:
    async with get_connection() as conn:
        cursor = await conn.execute("SELECT * FROM tasks WHERE id = ?", (task_id,))
        row = await cursor.fetchone()
        if row:
            return dict(row)
        return None

async def list_tasks(
    status: Optional[str] = None,
    limit: Optional[int] = None,
    offset: int = 0
) -> List[Dict[str, Any]]:
    order_clause = """
        CASE status
            WHEN 'uploading' THEN 0
            WHEN 'retrying' THEN 1
            WHEN 'queued' THEN 2
            WHEN 'pending' THEN 3
            WHEN 'paused' THEN 4
            WHEN 'failed' THEN 5
            WHEN 'completed' THEN 6
            WHEN 'cancelled' THEN 7
            ELSE 8
        END ASC, id DESC
    """
    use_limit = limit is not None and limit > 0
    async with get_connection() as conn:
        if status:
            if use_limit:
                cursor = await conn.execute(
                    "SELECT * FROM tasks WHERE status = ? ORDER BY id DESC LIMIT ? OFFSET ?",
                    (status, limit, offset)
                )
            else:
                cursor = await conn.execute(
                    "SELECT * FROM tasks WHERE status = ? ORDER BY id DESC",
                    (status,)
                )
            rows = await cursor.fetchall()
            return [dict(row) for row in rows]

        # Return every task (including all completed/cancelled history) by default
        # so finished uploads never disappear past 100 rows. Active uploading task stays pinned first.
        if not use_limit:
            cursor = await conn.execute(
                f"SELECT * FROM tasks ORDER BY {order_clause}"
            )
        elif offset == 0:
            cursor = await conn.execute(
                f"""
                SELECT * FROM (
                    SELECT * FROM tasks WHERE status NOT IN ('completed', 'cancelled')
                    UNION
                    SELECT * FROM (
                        SELECT * FROM tasks ORDER BY id DESC LIMIT ?
                    )
                )
                ORDER BY {order_clause}
                """,
                (limit,)
            )
        else:
            cursor = await conn.execute(
                f"SELECT * FROM tasks ORDER BY {order_clause} LIMIT ? OFFSET ?",
                (limit, offset)
            )
        rows = await cursor.fetchall()
        return [dict(row) for row in rows]

async def get_chat_aliases(target_chat: str) -> List[str]:
    """Returns target_chat plus any pre-/post-migration dialog IDs linked via migrated_to."""
    clean = str(target_chat).strip()
    aliases = {clean}
    async with get_connection() as conn:
        cursor = await conn.execute(
            "SELECT id, migrated_to FROM known_dialogs WHERE id = ? OR migrated_to = ?",
            (clean, clean),
        )
        for row in await cursor.fetchall():
            if row["id"]:
                aliases.add(str(row["id"]))
            if row["migrated_to"]:
                aliases.add(str(row["migrated_to"]))
    return list(aliases)

async def get_completed_tasks_by_chat(target_chat: str) -> List[Dict[str, Any]]:
    aliases = await get_chat_aliases(target_chat)
    async with get_connection() as conn:
        clauses = []
        params: List[str] = []
        for alias in aliases:
            clauses.append("(target_chat = ? OR target_chat LIKE ?)")
            params.extend([alias, f"%{alias}%"])
        where_sql = " OR ".join(clauses) if clauses else "(target_chat = ?)"
        if not params:
            params = [str(target_chat)]
        cursor = await conn.execute(
            f"""SELECT id, file_name, file_size, original_file_size, target_chat, chat_title, message_id, completed_at
               FROM tasks
               WHERE status = 'completed' AND ({where_sql})
               ORDER BY id DESC""",
            tuple(params)
        )
        rows = await cursor.fetchall()
        results = [dict(row) for row in rows]
        seen = {(str(r.get("file_name") or "").strip().lower(), int(r.get("file_size") or 0)) for r in results}
        cursor_synced = await conn.execute(
            f"""SELECT NULL AS id, file_name, file_size, original_file_size, target_chat,
                       '' AS chat_title, message_id, completed_at
                FROM synced_files
                WHERE {where_sql}
                ORDER BY synced_at DESC""",
            tuple(params)
        )
        for srow in await cursor_synced.fetchall():
            item = dict(srow)
            key = (str(item.get("file_name") or "").strip().lower(), int(item.get("file_size") or 0))
            if key not in seen:
                seen.add(key)
                results.append(item)
        return results

async def update_task_status(
    task_id: int,
    status: str,
    error_message: Optional[str] = None,
    message_id: Optional[int] = None,
    next_retry_at: Optional[float] = None,
    clear_error: bool = False,
    reset_retry: bool = False
):
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    completed_at = now if status == "completed" else None
    async with get_connection() as conn:
        query = """
            UPDATE tasks 
            SET status = ?, 
                error_message = CASE WHEN ? THEN NULL ELSE COALESCE(?, error_message) END,
                message_id = COALESCE(?, message_id),
                next_retry_at = COALESCE(?, next_retry_at),
                retry_count = CASE WHEN ? THEN 0 ELSE retry_count END,
                completed_at = CASE WHEN ? = 'completed' THEN ? ELSE completed_at END,
                updated_at = ?
            WHERE id = ?
        """
        await conn.execute(
            query,
            (
                status,
                1 if clear_error else 0,
                error_message,
                message_id,
                next_retry_at,
                1 if reset_retry else 0,
                status,
                completed_at,
                now,
                task_id,
            )
        )
        await conn.commit()

async def record_parts_batch(
    task_id: int,
    parts: List[tuple],
    completed_count: Optional[int] = None,
    bytes_uploaded: Optional[int] = None,
):
    """Records a batch of completed chunks in a single SQLite WAL transaction."""
    if not parts:
        return
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    async with get_connection() as conn:
        await conn.executemany(
            """
            INSERT OR IGNORE INTO task_parts (task_id, part_index, part_size, uploaded_at)
            VALUES (?, ?, ?, ?)
            """,
            [(task_id, p_idx, p_sz, ts) for p_idx, p_sz, ts in parts],
        )
        if completed_count is None or bytes_uploaded is None:
            cursor = await conn.execute(
                "SELECT COUNT(*), COALESCE(SUM(part_size), 0) FROM task_parts WHERE task_id = ?",
                (task_id,)
            )
            completed_count, bytes_uploaded = await cursor.fetchone()

        await conn.execute(
            """
            UPDATE tasks
            SET completed_parts = ?, bytes_uploaded = ?, updated_at = ?
            WHERE id = ?
            """,
            (completed_count, bytes_uploaded, now, task_id)
        )
        await conn.commit()

async def record_part_upload(task_id: int, part_index: int, part_size: int, timestamp: float):
    """Records that a part has been uploaded and updates tasks totals."""
    await record_parts_batch(task_id, [(part_index, part_size, timestamp)])

async def get_completed_parts(task_id: int) -> Set[int]:
    """Returns set of part_indexes already uploaded for this task."""
    async with get_connection() as conn:
        cursor = await conn.execute(
            "SELECT part_index FROM task_parts WHERE task_id = ?",
            (task_id,)
        )
        rows = await cursor.fetchall()
        return {row[0] for row in rows}

async def delete_task_part(task_id: int, part_index: int):
    """Removes a single missing/corrupt part record so it can be re-uploaded."""
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    async with get_connection() as conn:
        await conn.execute(
            "DELETE FROM task_parts WHERE task_id = ? AND part_index = ?",
            (task_id, part_index)
        )
        cursor = await conn.execute(
            "SELECT COUNT(*), COALESCE(SUM(part_size), 0) FROM task_parts WHERE task_id = ?",
            (task_id,)
        )
        completed_count, bytes_uploaded = await cursor.fetchone()
        await conn.execute(
            """
            UPDATE tasks
            SET completed_parts = ?, bytes_uploaded = ?, updated_at = ?
            WHERE id = ?
            """,
            (completed_count, bytes_uploaded, now, task_id)
        )
        await conn.commit()

async def reset_task_parts(task_id: int, new_file_id: int):
    """Resets parts if Telegram discarded remote parts and new file_id is required."""
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    async with get_connection() as conn:
        await conn.execute("DELETE FROM task_parts WHERE task_id = ?", (task_id,))
        await conn.execute(
            """
            UPDATE tasks 
            SET file_id = ?, completed_parts = 0, bytes_uploaded = 0, updated_at = ?
            WHERE id = ?
            """,
            (new_file_id, now, task_id)
        )
        await conn.commit()

async def increment_task_retry(task_id: int, error_message: str, next_retry_at: float):
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    async with get_connection() as conn:
        await conn.execute(
            """
            UPDATE tasks 
            SET retry_count = retry_count + 1,
                error_message = ?,
                next_retry_at = ?,
                status = 'retrying',
                updated_at = ?
            WHERE id = ?
            """,
            (error_message, next_retry_at, now, task_id)
        )
        await conn.commit()

async def delete_task(task_id: int) -> bool:
    async with get_connection() as conn:
        cursor = await conn.execute("DELETE FROM tasks WHERE id = ?", (task_id,))
        await conn.commit()
        return cursor.rowcount > 0

async def clear_completed_tasks() -> int:
    async with get_connection() as conn:
        cursor = await conn.execute("DELETE FROM tasks WHERE status IN ('completed', 'failed', 'cancelled')")
        await conn.commit()
        return cursor.rowcount

async def get_protected_upload_paths() -> Set[str]:
    """Returns resolved file paths referenced by active, paused, queued, or retrying tasks."""
    async with get_connection() as conn:
        cursor = await conn.execute(
            """
            SELECT file_path FROM tasks
            WHERE status IN ('queued', 'uploading', 'retrying', 'paused')
              AND file_path IS NOT NULL
            """
        )
        rows = await cursor.fetchall()
        protected: Set[str] = set()
        for row in rows:
            raw_path = row["file_path"]
            if raw_path:
                resolved_raw = resolve_uploads_path(str(raw_path))
                try:
                    protected.add(str(Path(resolved_raw).resolve()))
                except Exception:
                    protected.add(resolved_raw)
        return protected

async def get_pending_or_resumable_tasks() -> List[Dict[str, Any]]:
    """Returns tasks that should be processed in strict sequence_order/id order."""
    async with get_connection() as conn:
        cursor = await conn.execute(
            """
            SELECT * FROM tasks 
            WHERE status IN ('queued', 'uploading', 'retrying')
            ORDER BY CASE WHEN COALESCE(sequence_order, 0) > 0 THEN sequence_order ELSE id END ASC, id ASC
            """
        )
        rows = await cursor.fetchall()
        return [dict(row) for row in rows]


async def cancel_queued_tasks() -> List[Dict[str, Any]]:
    """Cancels all queued and waiting-to-retry tasks (never deletes originals; returns rows for staging cleanup)."""
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    async with get_connection() as conn:
        cursor = await conn.execute(
            "SELECT * FROM tasks WHERE status IN ('queued', 'retrying')"
        )
        rows = [dict(r) for r in await cursor.fetchall()]
        if rows:
            await conn.execute(
                """
                UPDATE tasks
                SET status = 'cancelled', updated_at = ?, next_retry_at = 0
                WHERE status IN ('queued', 'retrying')
                """,
                (now,),
            )
            await conn.commit()
        return rows


async def set_skip_order_hold(task_id: int, skip: bool = True) -> bool:
    """Marks a task so strict delivery order stops blocking later uploads behind it."""
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    async with get_connection() as conn:
        cursor = await conn.execute(
            "UPDATE tasks SET skip_order_hold = ?, updated_at = ? WHERE id = ?",
            (1 if skip else 0, now, task_id),
        )
        await conn.commit()
        return cursor.rowcount > 0


async def get_tasks_by_session(session_id: str) -> List[Dict[str, Any]]:
    async with get_connection() as conn:
        cursor = await conn.execute(
            "SELECT * FROM tasks WHERE session_id = ? ORDER BY sequence_order ASC, id ASC",
            (session_id,),
        )
        rows = await cursor.fetchall()
        return [dict(r) for r in rows]


async def get_latest_session_id() -> Optional[str]:
    async with get_connection() as conn:
        cursor = await conn.execute(
            "SELECT session_id FROM tasks WHERE session_id IS NOT NULL AND session_id != '' ORDER BY id DESC LIMIT 1"
        )
        row = await cursor.fetchone()
        return row["session_id"] if row else None


async def has_earlier_blocking_task(task: Dict[str, Any]) -> bool:
    """
    Returns True if an earlier task in the same session (or overall if no session_id)
    is still queued/uploading/retrying and has NOT had skip_order_hold enabled.
    """
    task_id = int(task["id"])
    seq = int(task.get("sequence_order") or 0)
    sid = (task.get("session_id") or "").strip()
    async with get_connection() as conn:
        if sid and seq > 0:
            cursor = await conn.execute(
                """
                SELECT 1 FROM tasks
                WHERE session_id = ?
                  AND id != ?
                  AND status IN ('queued', 'uploading', 'retrying')
                  AND COALESCE(skip_order_hold, 0) = 0
                  AND (COALESCE(sequence_order, 0) < ? OR (COALESCE(sequence_order, 0) = ? AND id < ?))
                LIMIT 1
                """,
                (sid, task_id, seq, seq, task_id),
            )
        else:
            cursor = await conn.execute(
                """
                SELECT 1 FROM tasks
                WHERE id < ?
                  AND status IN ('queued', 'uploading', 'retrying')
                  AND COALESCE(skip_order_hold, 0) = 0
                LIMIT 1
                """,
                (task_id,),
            )
        return (await cursor.fetchone()) is not None

async def pause_all_active_tasks() -> int:
    """Marks all uploading, queued, and retrying tasks as paused while preserving uploaded parts."""
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    async with get_connection() as conn:
        cursor = await conn.execute(
            """
            UPDATE tasks
            SET status = 'paused',
                error_message = NULL,
                next_retry_at = NULL,
                updated_at = ?
            WHERE status IN ('queued', 'uploading', 'retrying')
            """,
            (now,)
        )
        await conn.commit()
        return cursor.rowcount

async def resume_all_paused_tasks() -> int:
    """Re-queues all paused tasks so they resume cleanly from their last saved chunk."""
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    async with get_connection() as conn:
        cursor = await conn.execute(
            """
            UPDATE tasks
            SET status = 'queued',
                error_message = NULL,
                next_retry_at = 0,
                retry_count = 0,
                updated_at = ?
            WHERE status = 'paused'
            """,
            (now,)
        )
        await conn.commit()
        return cursor.rowcount

async def get_dashboard_stats() -> Dict[str, Any]:
    async with get_connection() as conn:
        cursor = await conn.execute("""
            SELECT 
                COUNT(*) as total_tasks,
                COALESCE(SUM(CASE WHEN status = 'completed' THEN 1 ELSE 0 END), 0) as completed_tasks,
                COALESCE(SUM(CASE WHEN status IN ('uploading', 'queued', 'retrying') THEN 1 ELSE 0 END), 0) as active_tasks,
                COALESCE(SUM(CASE WHEN status = 'failed' THEN 1 ELSE 0 END), 0) as failed_tasks,
                COALESCE(SUM(CASE WHEN status = 'paused' THEN 1 ELSE 0 END), 0) as paused_tasks,
                COALESCE(SUM(CASE WHEN status = 'completed' THEN file_size ELSE bytes_uploaded END), 0) as total_bytes_transferred
            FROM tasks
        """)
        row = await cursor.fetchone()
        return dict(row)

async def save_known_dialog(
    dialog_id: str,
    title: str,
    username: Optional[str] = None,
    d_type: str = "group",
    unhide: bool = False,
) -> None:
    """Saves or updates a Telegram dialog/group in persistent SQLite storage."""
    async with get_connection() as conn:
        if unhide:
            await conn.execute("""
                INSERT INTO known_dialogs (id, title, username, type, hidden, updated_at)
                VALUES (?, ?, ?, ?, 0, ?)
                ON CONFLICT(id) DO UPDATE SET
                    title = excluded.title,
                    username = COALESCE(excluded.username, known_dialogs.username),
                    type = excluded.type,
                    hidden = 0,
                    updated_at = excluded.updated_at
            """, (str(dialog_id), title, username, d_type, time.time()))
        else:
            await conn.execute("""
                INSERT INTO known_dialogs (id, title, username, type, hidden, updated_at)
                VALUES (?, ?, ?, ?, 0, ?)
                ON CONFLICT(id) DO UPDATE SET
                    title = excluded.title,
                    username = COALESCE(excluded.username, known_dialogs.username),
                    type = excluded.type,
                    updated_at = excluded.updated_at
            """, (str(dialog_id), title, username, d_type, time.time()))
        await conn.commit()

async def hide_known_dialog(dialog_id: str) -> None:
    """Marks a dialog hidden so it does not appear in dropdowns or get re-seeded from tasks history."""
    aliases = await get_chat_aliases(dialog_id)
    now = time.time()
    async with get_connection() as conn:
        for cid in aliases:
            await conn.execute("""
                INSERT INTO known_dialogs (id, title, type, hidden, updated_at)
                VALUES (?, ?, 'group', 1, ?)
                ON CONFLICT(id) DO UPDATE SET
                    hidden = 1,
                    updated_at = excluded.updated_at
            """, (cid, cid, now))
        await conn.commit()

async def get_hidden_dialog_ids() -> Set[str]:
    async with get_connection() as conn:
        cursor = await conn.execute("SELECT id FROM known_dialogs WHERE COALESCE(hidden, 0) = 1")
        return {str(row["id"]) for row in await cursor.fetchall()}

async def mark_dialog_migrated(old_id: str, new_id: str, title: Optional[str] = None, username: Optional[str] = None, d_type: str = "group") -> None:
    """Records a Telegram basic-group -> supergroup migration and ensures the new supergroup dialog exists."""
    now = time.time()
    async with get_connection() as conn:
        await conn.execute("""
            INSERT INTO known_dialogs (id, title, username, type, migrated_to, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                migrated_to = excluded.migrated_to,
                title = COALESCE(NULLIF(excluded.title, ''), known_dialogs.title),
                updated_at = excluded.updated_at
        """, (str(old_id), title or str(old_id), username, d_type, str(new_id), now))
        await conn.execute("""
            INSERT INTO known_dialogs (id, title, username, type, migrated_to, hidden, updated_at)
            VALUES (?, ?, ?, ?, NULL, 0, ?)
            ON CONFLICT(id) DO UPDATE SET
                title = CASE WHEN COALESCE(excluded.title, '') != '' AND excluded.title != excluded.id THEN excluded.title ELSE known_dialogs.title END,
                username = COALESCE(excluded.username, known_dialogs.username),
                migrated_to = NULL,
                updated_at = excluded.updated_at
        """, (str(new_id), title or str(new_id), username, d_type, now))
        await conn.commit()

async def get_known_dialogs() -> List[Dict[str, Any]]:
    """Retrieves active Telegram dialogs, seeded from known_dialogs and existing tasks history."""
    async with get_connection() as conn:
        cursor = await conn.execute("""
            SELECT id, title, username, type, migrated_to, COALESCE(hidden, 0) AS hidden
            FROM known_dialogs ORDER BY updated_at DESC
        """)
        rows = await cursor.fetchall()
        seen = {str(r["id"]) for r in rows}
        dialogs = [
            {
                "id": r["id"],
                "title": r["title"],
                "username": r["username"],
                "type": r["type"],
            }
            for r in rows
            if not r["migrated_to"] and not r["hidden"]
        ]

        # Backfill from tasks table if any known group has not been saved yet
        cursor2 = await conn.execute("""
            SELECT DISTINCT target_chat, chat_title FROM tasks WHERE target_chat IS NOT NULL
        """)
        task_rows = await cursor2.fetchall()
        for tr in task_rows:
            cid = str(tr["target_chat"])
            if cid not in seen:
                ctitle = tr["chat_title"] or cid
                cleaned_title = (
                    ctitle.replace("👥 ", "")
                          .replace("📢 ", "")
                          .replace(" (group)", "")
                          .replace(" (channel)", "")
                          .strip()
                )
                d_item = {
                    "id": cid,
                    "title": cleaned_title,
                    "username": None,
                    "type": "group"
                }
                dialogs.append(d_item)
                seen.add(cid)
                try:
                    await conn.execute("""
                        INSERT OR IGNORE INTO known_dialogs (id, title, username, type, updated_at)
                        VALUES (?, ?, ?, ?, ?)
                    """, (cid, cleaned_title, None, "group", time.time()))
                except Exception:
                    pass
        await conn.commit()
        return dialogs

async def get_dialog_migrations() -> List[Dict[str, str]]:
    """Returns basic-group -> supergroup ID mappings so mobile clients deduplicate migrated chats."""
    async with get_connection() as conn:
        cursor = await conn.execute(
            "SELECT id AS old_id, migrated_to AS new_id, title FROM known_dialogs WHERE COALESCE(migrated_to, '') != ''"
        )
        return [dict(r) for r in await cursor.fetchall()]

def normalize_sync_ts_ms(value: Any, default_ms: Optional[int] = None) -> int:
    """Normalizes seconds (Mac float) or milliseconds (Android long) into integer Unix ms."""
    if value is None or value == "":
        return int(default_ms if default_ms is not None else time.time() * 1000)
    try:
        num = float(value)
    except (TypeError, ValueError):
        return int(default_ms if default_ms is not None else time.time() * 1000)
    if num <= 0:
        return int(default_ms if default_ms is not None else 0)
    return int(round(num * 1000)) if num < 1_000_000_000_000 else int(round(num))


async def get_completed_signatures_for_sync() -> List[Dict[str, Any]]:
    """Returns minimal completed file signatures for mobile/cloud duplicate-check sync."""
    async with get_connection() as conn:
        cursor = await conn.execute("""
            SELECT t.file_name, t.file_size, t.original_file_size,
                   COALESCE(NULLIF(k.migrated_to, ''), t.target_chat) AS target_chat,
                   t.message_id, t.completed_at
            FROM tasks t
            LEFT JOIN known_dialogs k ON k.id = t.target_chat
            WHERE t.status = 'completed'
            ORDER BY t.id DESC
        """)
        rows = [dict(r) for r in await cursor.fetchall()]
        seen = {
            (str(r.get("target_chat") or "").strip(), str(r.get("file_name") or "").strip().lower(), int(r.get("file_size") or 0))
            for r in rows
        }
        cursor_synced = await conn.execute("""
            SELECT s.file_name, s.file_size, s.original_file_size,
                   COALESCE(NULLIF(k.migrated_to, ''), s.target_chat) AS target_chat,
                   s.message_id, s.completed_at
            FROM synced_files s
            LEFT JOIN known_dialogs k ON k.id = s.target_chat
            ORDER BY s.synced_at DESC
        """)
        for srow in await cursor_synced.fetchall():
            item = dict(srow)
            key = (
                str(item.get("target_chat") or "").strip(),
                str(item.get("file_name") or "").strip().lower(),
                int(item.get("file_size") or 0),
            )
            if key not in seen:
                seen.add(key)
                rows.append(item)
        return rows


async def get_cloud_sync_snapshot() -> Dict[str, Any]:
    """Exports secret-free local dialogs, hidden IDs, migrations, and completed signatures."""
    await get_known_dialogs()  # Backfill any tasks target_chat entries into known_dialogs
    async with get_connection() as conn:
        cursor = await conn.execute("""
            SELECT id, title, username, type, migrated_to, COALESCE(hidden, 0) AS hidden, updated_at
            FROM known_dialogs
        """)
        dialogs = []
        hidden_dialogs = []
        migrations = []
        for r in await cursor.fetchall():
            cid = str(r["id"])
            ts_ms = normalize_sync_ts_ms(r["updated_at"])
            mig_to = str(r["migrated_to"] or "").strip()
            if mig_to:
                migrations.append({
                    "old_id": cid,
                    "new_id": mig_to,
                    "title": r["title"] or mig_to,
                    "updated_at": ts_ms,
                })
            elif r["hidden"]:
                hidden_dialogs.append({"id": cid, "updated_at": ts_ms})
            else:
                dialogs.append({
                    "id": cid,
                    "title": r["title"] or cid,
                    "username": r["username"],
                    "type": r["type"] or "group",
                    "updated_at": ts_ms,
                })
    completed_files = await get_completed_signatures_for_sync()
    split_sets = await get_completed_split_sets_for_sync()
    return {
        "version": 1,
        "updated_at": int(time.time() * 1000),
        "dialogs": dialogs,
        "hidden_dialogs": hidden_dialogs,
        "migrations": migrations,
        "completed_files": completed_files,
        "split_sets": split_sets,
    }


async def get_completed_split_sets_for_sync() -> List[Dict[str, Any]]:
    """Returns secret-free parent_sha256 split-set records for cross-platform duplicate tracking."""
    async with get_connection() as conn:
        cursor = await conn.execute("""
            SELECT COALESCE(NULLIF(k.migrated_to, ''), s.target_chat) AS target_chat,
                   s.parent_sha256, s.source_name, s.source_size, s.total_parts,
                   s.first_message_id, s.completed_at
            FROM completed_split_sets s
            LEFT JOIN known_dialogs k ON k.id = s.target_chat
            ORDER BY s.completed_at DESC
        """)
        rows = []
        for r in await cursor.fetchall():
            rows.append({
                "target_chat": str(r["target_chat"] or "").strip(),
                "parent_sha256": str(r["parent_sha256"] or "").strip().lower(),
                "source_name": str(r["source_name"] or "").strip(),
                "source_size": int(r["source_size"] or 0),
                "total_parts": int(r["total_parts"] or 0),
                "first_message_id": int(r["first_message_id"]) if r["first_message_id"] is not None else None,
                "completed_at": int(r["completed_at"] or 0),
            })
        return rows


async def upsert_completed_split_sets(items: List[Dict[str, Any]]) -> None:
    if not items:
        return
    now_ms = int(time.time() * 1000)
    async with get_connection() as conn:
        for s in items:
            tchat = str(s.get("target_chat") or "").strip()
            phash = str(s.get("parent_sha256") or "").strip().lower()
            sname = str(s.get("source_name") or "").strip()
            if not tchat or not phash or not sname:
                continue
            ssize = int(s.get("source_size") or 0)
            tparts = int(s.get("total_parts") or 0)
            fmsg = s.get("first_message_id")
            fmsg_val = int(fmsg) if fmsg is not None else None
            comp_ms = normalize_sync_ts_ms(s.get("completed_at"), now_ms)
            await conn.execute("""
                INSERT INTO completed_split_sets (
                    target_chat, parent_sha256, source_name, source_size, total_parts, first_message_id, completed_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(target_chat, parent_sha256) DO UPDATE SET
                    source_name = CASE WHEN excluded.source_name != '' THEN excluded.source_name ELSE completed_split_sets.source_name END,
                    source_size = MAX(completed_split_sets.source_size, excluded.source_size),
                    total_parts = MAX(completed_split_sets.total_parts, excluded.total_parts),
                    first_message_id = COALESCE(completed_split_sets.first_message_id, excluded.first_message_id),
                    completed_at = MAX(completed_split_sets.completed_at, excluded.completed_at)
            """, (tchat, phash, sname, ssize, tparts, fmsg_val, comp_ms))
        await conn.commit()


async def apply_cloud_sync_snapshot(merged: Dict[str, Any]) -> None:
    """Atomically persists merged cloud sync state into known_dialogs and synced_files."""
    now_sec = time.time()
    async with get_connection() as conn:
        for mig in merged.get("migrations", []):
            old_id = str(mig.get("old_id") or "").strip()
            new_id = str(mig.get("new_id") or "").strip()
            if not old_id or not new_id or old_id == new_id:
                continue
            ts_sec = normalize_sync_ts_ms(mig.get("updated_at"), int(now_sec * 1000)) / 1000.0
            title = (mig.get("title") or new_id).strip() or new_id
            await conn.execute("""
                INSERT INTO known_dialogs (id, title, type, migrated_to, hidden, updated_at)
                VALUES (?, ?, 'group', ?, 0, ?)
                ON CONFLICT(id) DO UPDATE SET
                    migrated_to = excluded.migrated_to,
                    title = CASE WHEN COALESCE(excluded.title, '') != '' AND excluded.title != excluded.id THEN excluded.title ELSE known_dialogs.title END,
                    updated_at = MAX(known_dialogs.updated_at, excluded.updated_at)
            """, (old_id, title, new_id, ts_sec))

        for dlg in merged.get("dialogs", []):
            cid = str(dlg.get("id") or "").strip()
            if not cid:
                continue
            title = (dlg.get("title") or cid).strip() or cid
            username = dlg.get("username")
            d_type = (dlg.get("type") or "group").strip() or "group"
            ts_sec = normalize_sync_ts_ms(dlg.get("updated_at"), int(now_sec * 1000)) / 1000.0
            await conn.execute("""
                INSERT INTO known_dialogs (id, title, username, type, migrated_to, hidden, updated_at)
                VALUES (?, ?, ?, ?, NULL, 0, ?)
                ON CONFLICT(id) DO UPDATE SET
                    title = CASE WHEN excluded.title != excluded.id OR known_dialogs.title = known_dialogs.id THEN excluded.title ELSE known_dialogs.title END,
                    username = COALESCE(excluded.username, known_dialogs.username),
                    type = COALESCE(NULLIF(excluded.type, ''), known_dialogs.type),
                    migrated_to = NULL,
                    hidden = 0,
                    updated_at = MAX(known_dialogs.updated_at, excluded.updated_at)
            """, (cid, title, username, d_type, ts_sec))

        for hd in merged.get("hidden_dialogs", []):
            cid = str(hd.get("id") or "").strip()
            if not cid:
                continue
            ts_sec = normalize_sync_ts_ms(hd.get("updated_at"), int(now_sec * 1000)) / 1000.0
            await conn.execute("""
                INSERT INTO known_dialogs (id, title, type, migrated_to, hidden, updated_at)
                VALUES (?, ?, 'group', NULL, 1, ?)
                ON CONFLICT(id) DO UPDATE SET
                    hidden = 1,
                    migrated_to = NULL,
                    updated_at = MAX(known_dialogs.updated_at, excluded.updated_at)
            """, (cid, cid, ts_sec))

        for item in merged.get("completed_files", []):
            fname = str(item.get("file_name") or "").strip()
            tchat = str(item.get("target_chat") or "").strip()
            if not fname or not tchat:
                continue
            fsize = int(item.get("file_size") or 0)
            orig = item.get("original_file_size")
            orig_val = int(orig) if orig is not None else None
            msg_id = item.get("message_id")
            msg_val = int(msg_id) if msg_id is not None else None
            comp_at = item.get("completed_at")
            comp_str = str(comp_at) if comp_at is not None else None
            await conn.execute("""
                INSERT INTO synced_files (target_chat, file_name, file_size, original_file_size, message_id, completed_at, synced_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(target_chat, file_name, file_size) DO UPDATE SET
                    original_file_size = COALESCE(excluded.original_file_size, synced_files.original_file_size),
                    message_id = COALESCE(excluded.message_id, synced_files.message_id),
                    completed_at = COALESCE(excluded.completed_at, synced_files.completed_at),
                    synced_at = excluded.synced_at
            """, (tchat, fname, fsize, orig_val, msg_val, comp_str, now_sec))

        for s in merged.get("split_sets", []):
            tchat = str(s.get("target_chat") or "").strip()
            phash = str(s.get("parent_sha256") or "").strip().lower()
            sname = str(s.get("source_name") or "").strip()
            if not tchat or not phash or not sname:
                continue
            ssize = int(s.get("source_size") or 0)
            tparts = int(s.get("total_parts") or 0)
            fmsg = s.get("first_message_id")
            fmsg_val = int(fmsg) if fmsg is not None else None
            comp_ms = normalize_sync_ts_ms(s.get("completed_at"), int(now_sec * 1000))
            await conn.execute("""
                INSERT INTO completed_split_sets (
                    target_chat, parent_sha256, source_name, source_size, total_parts, first_message_id, completed_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(target_chat, parent_sha256) DO UPDATE SET
                    source_name = CASE WHEN excluded.source_name != '' THEN excluded.source_name ELSE completed_split_sets.source_name END,
                    source_size = MAX(completed_split_sets.source_size, excluded.source_size),
                    total_parts = MAX(completed_split_sets.total_parts, excluded.total_parts),
                    first_message_id = COALESCE(completed_split_sets.first_message_id, excluded.first_message_id),
                    completed_at = MAX(completed_split_sets.completed_at, excluded.completed_at)
            """, (tchat, phash, sname, ssize, tparts, fmsg_val, comp_ms))

        await conn.commit()


async def add_notification(
    event_type: str,
    title: str,
    body: str,
    level: str = "info",
    telegram_sent: bool = False,
) -> Dict[str, Any]:
    """Stores a redacted notification entry and keeps the latest 500 items."""
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    async with get_connection() as conn:
        cursor = await conn.execute(
            """
            INSERT INTO notifications (event_type, title, body, level, telegram_sent, is_read, created_at)
            VALUES (?, ?, ?, ?, ?, 0, ?)
            """,
            (event_type, title, body, level, 1 if telegram_sent else 0, now),
        )
        nid = cursor.lastrowid
        await conn.execute(
            """
            DELETE FROM notifications
            WHERE id NOT IN (SELECT id FROM notifications ORDER BY id DESC LIMIT 500)
            """
        )
        await conn.commit()
    return {
        "id": nid,
        "event_type": event_type,
        "title": title,
        "body": body,
        "level": level,
        "telegram_sent": bool(telegram_sent),
        "is_read": False,
        "created_at": now,
    }


async def list_notifications(limit: int = 100, unread_only: bool = False) -> List[Dict[str, Any]]:
    safe_limit = max(1, min(500, int(limit or 100)))
    async with get_connection() as conn:
        if unread_only:
            cursor = await conn.execute(
                "SELECT * FROM notifications WHERE is_read = 0 ORDER BY id DESC LIMIT ?",
                (safe_limit,),
            )
        else:
            cursor = await conn.execute(
                "SELECT * FROM notifications ORDER BY id DESC LIMIT ?",
                (safe_limit,),
            )
        rows = await cursor.fetchall()
        out = []
        for r in rows:
            item = dict(r)
            item["telegram_sent"] = bool(item.get("telegram_sent"))
            item["is_read"] = bool(item.get("is_read"))
            out.append(item)
        return out


async def count_unread_notifications() -> int:
    async with get_connection() as conn:
        cursor = await conn.execute("SELECT COUNT(*) FROM notifications WHERE is_read = 0")
        row = await cursor.fetchone()
        return int(row[0] or 0) if row else 0


async def mark_all_notifications_read() -> int:
    async with get_connection() as conn:
        cursor = await conn.execute("UPDATE notifications SET is_read = 1 WHERE is_read = 0")
        await conn.commit()
        return cursor.rowcount


async def clear_notifications() -> int:
    async with get_connection() as conn:
        cursor = await conn.execute("DELETE FROM notifications")
        await conn.commit()
        return cursor.rowcount


def _db_files_total_bytes() -> int:
    total = 0
    for suffix in ("", "-wal", "-shm"):
        fp = Path(str(DB_PATH) + suffix)
        if fp.exists() and fp.is_file():
            try:
                total += fp.stat().st_size
            except OSError:
                pass
    return total


async def vacuum_db() -> Dict[str, int]:
    """Checkpoints WAL and runs SQLite VACUUM in autocommit mode to reclaim unused DB pages safely."""
    before = _db_files_total_bytes()
    async with aiosqlite.connect(DB_PATH, isolation_level=None) as conn:
        async with conn.execute("PRAGMA wal_checkpoint(TRUNCATE);") as cur:
            await cur.fetchall()
        await conn.execute("VACUUM;")
    after = _db_files_total_bytes()
    return {"before_bytes": before, "after_bytes": after, "freed_bytes": max(0, before - after)}


async def attach_split_set_metadata(
    task_ids: List[int],
    parent_sha256: str,
    split_total_parts: int,
    source_name: str,
    source_size: int,
) -> None:
    """Tags queued binary split part tasks with parent SHA-256 so completion records a cross-platform split set."""
    clean_ids = [int(i) for i in task_ids if i]
    phash = str(parent_sha256 or "").strip().lower()
    if not clean_ids or not phash or int(split_total_parts or 0) <= 0:
        return
    placeholders = ",".join("?" for _ in clean_ids)
    async with get_connection() as conn:
        await conn.execute(
            f"""
            UPDATE tasks
            SET parent_sha256 = ?, split_total_parts = ?, source_name = ?, source_size = ?
            WHERE id IN ({placeholders})
            """,
            (phash, int(split_total_parts), str(source_name or "").strip(), int(source_size or 0), *clean_ids),
        )
        await conn.commit()


async def record_split_set_if_complete(completed_task: Optional[Dict[str, Any]]) -> bool:
    """Records a parent_sha256 row in completed_split_sets once all binary parts for that set finish."""
    if not completed_task:
        return False
    phash = str(completed_task.get("parent_sha256") or "").strip().lower()
    tchat = str(completed_task.get("target_chat") or "").strip()
    required = int(completed_task.get("split_total_parts") or 0)
    if not phash or not tchat or required <= 0:
        return False
    async with get_connection() as conn:
        cur = await conn.execute(
            """
            SELECT file_name, file_size, message_id, source_name, source_size, split_total_parts
            FROM tasks
            WHERE target_chat = ? AND LOWER(parent_sha256) = ? AND status = 'completed' AND split_total_parts > 0
            ORDER BY id ASC
            """,
            (tchat, phash),
        )
        rows = await cur.fetchall()
        completed_by_name: Dict[str, Any] = {}
        src_name = str(completed_task.get("source_name") or "").strip()
        src_size = int(completed_task.get("source_size") or 0)
        for r in rows:
            fname = str(r["file_name"] or "").strip()
            if not fname or fname.lower().endswith(".restore_info.txt"):
                continue
            tot = int(r["split_total_parts"] or 0)
            if tot > required:
                required = tot
            if not src_name and r["source_name"]:
                src_name = str(r["source_name"]).strip()
            if src_size <= 0 and r["source_size"]:
                src_size = int(r["source_size"])
            key = fname.lower()
            msg_id = int(r["message_id"]) if r["message_id"] is not None else None
            if key not in completed_by_name or (completed_by_name[key][1] is None and msg_id is not None):
                completed_by_name[key] = (int(r["file_size"] or 0), msg_id)

        if len(completed_by_name) < required:
            return False

        msg_ids = [v[1] for v in completed_by_name.values() if v[1] is not None and v[1] > 0]
        first_msg = min(msg_ids) if msg_ids else None
        final_name = src_name or str(completed_task.get("file_name") or "")
        final_size = src_size if src_size > 0 else sum(v[0] for v in completed_by_name.values())
        await conn.execute(
            """
            INSERT INTO completed_split_sets (
                target_chat, parent_sha256, source_name, source_size, total_parts, first_message_id, completed_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(target_chat, parent_sha256) DO UPDATE SET
                source_name = CASE WHEN excluded.source_name != '' THEN excluded.source_name ELSE completed_split_sets.source_name END,
                source_size = MAX(completed_split_sets.source_size, excluded.source_size),
                total_parts = MAX(completed_split_sets.total_parts, excluded.total_parts),
                first_message_id = COALESCE(completed_split_sets.first_message_id, excluded.first_message_id),
                completed_at = MAX(completed_split_sets.completed_at, excluded.completed_at)
            """,
            (tchat, phash, final_name, final_size, required, first_msg, int(time.time() * 1000)),
        )
        await conn.commit()
        return True


async def forget_completed_record(
    target_chat: str,
    file_name: str,
    file_size: int,
    message_id: Optional[int] = None,
    parent_sha256: str = "",
) -> int:
    """
    Removes a completed upload from local history (tasks completed rows, synced_files, completed_split_sets)
    so files deleted inside Telegram can be re-uploaded without disabling duplicate protection.
    Never touches Telegram or original disk files.
    """
    clean_chat = str(target_chat or "").strip()
    if not clean_chat:
        return 0
    norm_name = str(file_name or "").strip().lower()
    norm_hash = str(parent_sha256 or "").strip().lower()
    removed = 0
    async with get_connection() as conn:
        aliases = {clean_chat}
        cur = await conn.execute(
            "SELECT id, migrated_to FROM known_dialogs WHERE id = ? OR migrated_to = ?",
            (clean_chat, clean_chat),
        )
        for r in await cur.fetchall():
            if r["id"]:
                aliases.add(str(r["id"]))
            if r["migrated_to"]:
                aliases.add(str(r["migrated_to"]))
        alias_list = list(aliases)
        ph = ",".join("?" for _ in alias_list)

        if norm_name and int(file_size or 0) > 0:
            c1 = await conn.execute(
                f"DELETE FROM tasks WHERE status = 'completed' AND target_chat IN ({ph}) AND LOWER(file_name) = ? AND file_size = ?",
                (*alias_list, norm_name, int(file_size)),
            )
            removed += c1.rowcount
            c2 = await conn.execute(
                f"DELETE FROM synced_files WHERE target_chat IN ({ph}) AND LOWER(file_name) = ? AND (file_size = ? OR original_file_size = ?)",
                (*alias_list, norm_name, int(file_size), int(file_size)),
            )
            removed += c2.rowcount
        if message_id is not None and int(message_id) > 0:
            c3 = await conn.execute(
                f"DELETE FROM tasks WHERE status = 'completed' AND target_chat IN ({ph}) AND message_id = ?",
                (*alias_list, int(message_id)),
            )
            removed += c3.rowcount
            c4 = await conn.execute(
                f"DELETE FROM synced_files WHERE target_chat IN ({ph}) AND message_id = ?",
                (*alias_list, int(message_id)),
            )
            removed += c4.rowcount
        if norm_hash:
            c5 = await conn.execute(
                f"DELETE FROM completed_split_sets WHERE target_chat IN ({ph}) AND LOWER(parent_sha256) = ?",
                (*alias_list, norm_hash),
            )
            removed += c5.rowcount
        elif norm_name and int(file_size or 0) > 0:
            c6 = await conn.execute(
                f"DELETE FROM completed_split_sets WHERE target_chat IN ({ph}) AND LOWER(source_name) = ? AND source_size = ?",
                (*alias_list, norm_name, int(file_size)),
            )
            removed += c6.rowcount
        await conn.commit()
    return removed
