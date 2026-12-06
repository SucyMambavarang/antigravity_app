# -*- coding: utf-8 -*-
"""Sandboxed %TEMP% USERPROFILE builder with 21-col SQLite DB & transcript.jsonl fixtures."""

import json
import os
import shutil
import sqlite3
import sys
import tempfile
from pathlib import Path
from typing import Any, Dict, List, Optional

sys.dont_write_bytecode = True

CONVERSATION_SUMMARIES_SCHEMA = """
CREATE TABLE conversation_summaries (
    conversation_id TEXT PRIMARY KEY,
    title TEXT,
    preview TEXT,
    step_count INTEGER,
    last_modified_time TEXT,
    workspace_uris TEXT,
    status TEXT,
    source TEXT,
    project_id TEXT,
    agent_name TEXT,
    parent_conversation_id TEXT,
    nesting_depth INTEGER,
    battle_id TEXT,
    winning_conversation_id TEXT,
    not_fully_idle INTEGER,
    killed INTEGER,
    last_user_input_time TEXT,
    last_user_input_step_index INTEGER,
    app_data_dir TEXT,
    raw_summary TEXT,
    group_id TEXT
);
"""


class SandboxedHomeFixture:
    """Creates an isolated USERPROFILE in %TEMP% never touching real user data."""

    def __init__(self, prefix: str = "agy_e2e_home_") -> None:
        self._tmp_dir = tempfile.TemporaryDirectory(prefix=prefix)
        self.root = Path(self._tmp_dir.name)
        self.home_dir = self.root / "home"
        self.ag_dir = self.home_dir / ".gemini" / "antigravity"
        self.brain_dir = self.ag_dir / "brain"
        self.db_path = self.ag_dir / "conversation_summaries.db"
        self.bin_dir = self.root / "bin"
        self.home_dir.mkdir(parents=True, exist_ok=True)
        self.brain_dir.mkdir(parents=True, exist_ok=True)
        self.bin_dir.mkdir(parents=True, exist_ok=True)
        self._init_db()

    def _init_db(self) -> None:
        if self.db_path.exists():
            self.db_path.unlink()
        conn = sqlite3.connect(str(self.db_path))
        try:
            conn.execute(CONVERSATION_SUMMARIES_SCHEMA)
            conn.commit()
        finally:
            conn.close()

    def reset_empty(self) -> None:
        if self.brain_dir.exists():
            shutil.rmtree(str(self.brain_dir), ignore_errors=True)
        self.brain_dir.mkdir(parents=True, exist_ok=True)
        self._init_db()

    def corrupt_db(self) -> None:
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self.db_path.write_bytes(b"NOT_A_VALID_SQLITE_HEADER_CORRUPT_000000")

    def insert_db_row(
        self,
        conversation_id: str,
        title: str,
        preview: str = "Preview text",
        step_count: int = 4,
        last_modified_time: str = "2026-12-06T14:00:00Z",
        source: str = "antigravity",
        status: str = "IDLE",
        agent_name: str = "planner",
        parent_conversation_id: str = "",
        nesting_depth: int = 0,
    ) -> None:
        conn = sqlite3.connect(str(self.db_path))
        try:
            conn.execute(
                """
                INSERT OR REPLACE INTO conversation_summaries (
                    conversation_id, title, preview, step_count, last_modified_time,
                    workspace_uris, status, source, project_id, agent_name,
                    parent_conversation_id, nesting_depth, battle_id, winning_conversation_id,
                    not_fully_idle, killed, last_user_input_time, last_user_input_step_index,
                    app_data_dir, raw_summary, group_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    conversation_id,
                    title,
                    preview,
                    step_count,
                    last_modified_time,
                    json.dumps(["file:///D:/antigravity_app"]),
                    status,
                    source,
                    "proj-1",
                    agent_name,
                    parent_conversation_id,
                    nesting_depth,
                    "",
                    "",
                    0,
                    0,
                    last_modified_time,
                    1,
                    str(self.ag_dir),
                    title,
                    "grp-1",
                ),
            )
            conn.commit()
        finally:
            conn.close()

    def write_transcript_lines(self, conv_id: str, raw_lines: List[bytes], mtime_offset_sec: float = 0.0) -> Path:
        logs_dir = self.brain_dir / conv_id / ".system_generated" / "logs"
        logs_dir.mkdir(parents=True, exist_ok=True)
        t_path = logs_dir / "transcript.jsonl"
        with t_path.open("wb") as f:
            for line in raw_lines:
                f.write(line)
                if not line.endswith(b"\n"):
                    f.write(b"\n")
        if mtime_offset_sec != 0.0:
            st = t_path.stat()
            os.utime(str(t_path), (st.st_atime + mtime_offset_sec, st.st_mtime + mtime_offset_sec))
        return t_path

    def write_transcript_events(
        self, conv_id: str, events: List[Dict[str, Any]], mtime_offset_sec: float = 0.0
    ) -> Path:
        raw_lines = [json.dumps(ev, ensure_ascii=False).encode("utf-8") for ev in events]
        return self.write_transcript_lines(conv_id, raw_lines, mtime_offset_sec=mtime_offset_sec)

    def seed_standard_conversations(self) -> Dict[str, str]:
        normal_id = "11111111-1111-4111-8111-111111111111"
        sysmsg_id = "22222222-2222-4222-8222-222222222222"
        db_only_id = "33333333-3333-4333-8333-333333333333"

        self.insert_db_row(
            conversation_id=normal_id,
            title="Normal Multi-Turn Architecture Review",
            preview="Verify WebView bridge acceleration",
            step_count=4,
            last_modified_time="2026-12-06T14:10:00Z",
        )
        self.write_transcript_events(
            normal_id,
            [
                {
                    "type": "USER_INPUT",
                    "content": "<USER_REQUEST>\nNormal Multi-Turn Architecture Review\n</USER_REQUEST>",
                    "created_at": "2026-12-06T14:05:00Z",
                },
                {
                    "type": "PLANNER_RESPONSE",
                    "content": "Checking transparent acceleration endpoints.",
                    "tool_calls": [{"name": "read_file"}],
                    "created_at": "2026-12-06T14:06:00Z",
                },
                {
                    "type": "USER_INPUT",
                    "content": "Confirm fallback on disconnect.",
                    "created_at": "2026-12-06T14:09:00Z",
                },
                {
                    "type": "PLANNER_RESPONSE",
                    "content": "Fallback to direct cloud verified.",
                    "tool_calls": [],
                    "created_at": "2026-12-06T14:10:00Z",
                },
            ],
        )

        self.insert_db_row(
            conversation_id=sysmsg_id,
            title="Subagent Audit Summary",
            preview="Subagent completed boundary check",
            step_count=2,
            last_modified_time="2026-12-06T14:12:00Z",
            parent_conversation_id=normal_id,
            nesting_depth=1,
        )
        self.write_transcript_events(
            sysmsg_id,
            [
                {
                    "type": "USER_INPUT",
                    "content": "<SYSTEM_MESSAGE>\n[Message] internal subagent dispatch payload\n</SYSTEM_MESSAGE>",
                    "created_at": "2026-12-06T14:11:00Z",
                },
                {
                    "type": "PLANNER_RESPONSE",
                    "content": "Subagent boundary analysis complete.",
                    "tool_calls": [{"name": "run_command"}],
                    "created_at": "2026-12-06T14:12:00Z",
                },
            ],
            mtime_offset_sec=10.0,
        )

        self.insert_db_row(
            conversation_id=db_only_id,
            title="DB-Only Historical Summary",
            preview="Archived session without local transcript file",
            step_count=6,
            last_modified_time="2026-12-06T13:00:00Z",
        )

        return {
            "normal_id": normal_id,
            "sysmsg_id": sysmsg_id,
            "db_only_id": db_only_id,
        }

    def seed_huge_transcript(self, conv_id: str, min_bytes: int = 5 * 1024 * 1024) -> Path:
        self.insert_db_row(
            conversation_id=conv_id,
            title="Huge Stress Transcript",
            preview="Pagination benchmark conversation",
            step_count=12000,
            last_modified_time="2026-12-06T14:15:00Z",
        )
        logs_dir = self.brain_dir / conv_id / ".system_generated" / "logs"
        logs_dir.mkdir(parents=True, exist_ok=True)
        t_path = logs_dir / "transcript.jsonl"
        padding = "X" * 420
        written = 0
        idx = 0
        with t_path.open("wb") as f:
            while written < min_bytes or idx < 10500:
                stype = "USER_INPUT" if idx % 2 == 0 else "PLANNER_RESPONSE"
                ev = {
                    "type": stype,
                    "content": f"Turn {idx} payload {padding}",
                    "created_at": "2026-12-06T14:15:00Z",
                }
                line = (json.dumps(ev) + "\n").encode("utf-8")
                f.write(line)
                written += len(line)
                idx += 1
        return t_path

    def create_mock_adb_executable(self, scenario_script: str) -> Path:
        """Create a Windows adb.bat wrapper invoking a Python fake-adb script in bin_dir."""
        py_script = self.bin_dir / "fake_adb_impl.py"
        py_script.write_text(scenario_script, encoding="utf-8")
        bat_path = self.bin_dir / "adb.bat"
        py_exe = sys.executable
        bat_path.write_text(
            f'@echo off\r\n"{py_exe}" -B "%~dp0fake_adb_impl.py" %*\r\n',
            encoding="ascii",
        )
        return self.bin_dir

    def env_vars(self, prepend_bin_path: bool = False) -> Dict[str, str]:
        env = os.environ.copy()
        home_str = str(self.home_dir)
        drive, tail = os.path.splitdrive(home_str)
        env["USERPROFILE"] = home_str
        env["HOME"] = home_str
        if drive:
            env["HOMEDRIVE"] = drive
            env["HOMEPATH"] = tail or "\\"
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        if prepend_bin_path:
            env["PATH"] = str(self.bin_dir) + os.pathsep + env.get("PATH", "")
        return env

    def cleanup(self) -> None:
        import time as _time

        for attempt in range(10):
            try:
                self._tmp_dir.cleanup()
                return
            except (PermissionError, NotADirectoryError, OSError):
                if attempt == 9:
                    shutil.rmtree(self._tmp_dir.name, ignore_errors=True)
                    return
                _time.sleep(0.1)

    def __enter__(self) -> "SandboxedHomeFixture":
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.cleanup()
