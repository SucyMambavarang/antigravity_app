#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Antigravity PC Local Remote Bridge (v1.3.0)
- Zero-dependency Python HTTP/REST + Mobile Web Workspace server on 0.0.0.0:8765
- Direct LAN / WireGuard / Tailscale (<3ms) & automatic USB ADB Reverse (127.0.0.1:8765, <0.5ms)
- Reads live conversations & transcripts from ~/.gemini/antigravity/brain
- Sends messages & creates new conversations via native Antigravity `language_server agentapi`
"""

from __future__ import annotations

import argparse
import glob
import json
import os
import platform
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional

BRIDGE_VERSION = "1.3.0"
DEFAULT_PORT = 8765


def get_antigravity_brain_dir() -> Path:
    home = Path.home()
    return home / ".gemini" / "antigravity" / "brain"


def find_language_server_bin() -> Optional[str]:
    env_bin = os.environ.get("AGY_LANGUAGE_SERVER_BIN")
    if env_bin and os.path.isfile(env_bin):
        return env_bin

    local_app_data = os.environ.get("LOCALAPPDATA", "")
    candidates: List[str] = []
    if local_app_data:
        candidates.extend(
            sorted(
                glob.glob(os.path.join(local_app_data, "Programs", "Antigravity*", "resources", "bin", "language_server*.exe")),
                reverse=True,
            )
        )
        candidates.append(os.path.join(local_app_data, "Programs", "antigravity", "resources", "bin", "language_server.exe"))

    for c in candidates:
        if os.path.isfile(c):
            return c

    which_bin = shutil.which("language_server") or shutil.which("language_server.exe")
    return which_bin


def get_local_ipv4_addresses() -> List[str]:
    ips: List[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and not ip.startswith("169.254.") and ip not in ips:
                ips.append(ip)
    except Exception:
        pass

    # Prefer physical LAN (192.168.x.x) and VPN/WireGuard/Tailscale (10.x.x.x / 100.x.x.x) over virtual switches
    def sort_key(ip: str) -> int:
        if ip.startswith("192.168.") and not ip.startswith("192.168.200."):
            return 0
        if ip.startswith("10.") or ip.startswith("100."):
            return 1
        return 2

    ips.sort(key=sort_key)
    return ips


def list_conversations(limit: int = 40) -> List[Dict[str, Any]]:
    brain_dir = get_antigravity_brain_dir()
    if not brain_dir.is_dir():
        return []

    items: List[Dict[str, Any]] = []
    for entry in brain_dir.iterdir():
        if not entry.is_dir():
            continue
        transcript = entry / ".system_generated" / "logs" / "transcript.jsonl"
        if not transcript.is_file():
            continue
        try:
            stat = transcript.stat()
            mtime = stat.st_mtime
            preview_title = entry.name[:8]
            last_snippet = ""
            with transcript.open("r", encoding="utf-8", errors="replace") as f:
                lines = f.readlines()
            for raw in lines:
                try:
                    obj = json.loads(raw)
                    step_type = obj.get("type", "")
                    content = (obj.get("content") or "").strip()
                    if step_type == "USER_INPUT" and content:
                        cleaned = content.replace("<USER_REQUEST>", "").replace("</USER_REQUEST>", "").strip()
                        first_line = cleaned.splitlines()[0].strip() if cleaned else ""
                        if first_line and preview_title == entry.name[:8]:
                            preview_title = first_line[:60]
                        if first_line:
                            last_snippet = first_line[:90]
                    elif step_type == "PLANNER_RESPONSE" and content:
                        first_line = content.splitlines()[0].strip()
                        if first_line:
                            last_snippet = first_line[:90]
                except Exception:
                    continue

            items.append(
                {
                    "id": entry.name,
                    "title": preview_title,
                    "snippet": last_snippet,
                    "updatedAt": int(mtime * 1000),
                    "steps": len(lines),
                }
            )
        except Exception:
            continue

    items.sort(key=lambda x: x["updatedAt"], reverse=True)
    return items[:limit]


def read_conversation_steps(conv_id: str, since_line: int = 0) -> Dict[str, Any]:
    safe_id = os.path.basename(conv_id.strip())
    transcript = get_antigravity_brain_dir() / safe_id / ".system_generated" / "logs" / "transcript.jsonl"
    if not transcript.is_file():
        return {"id": safe_id, "totalLines": 0, "steps": []}

    with transcript.open("r", encoding="utf-8", errors="replace") as f:
        all_lines = f.readlines()

    total = len(all_lines)
    sliced = all_lines[max(0, since_line):]
    parsed_steps: List[Dict[str, Any]] = []

    for idx, raw in enumerate(sliced, start=max(0, since_line)):
        try:
            obj = json.loads(raw)
            step_type = obj.get("type", "")
            if step_type not in ("USER_INPUT", "PLANNER_RESPONSE"):
                continue
            content = (obj.get("content") or "").strip()
            if step_type == "USER_INPUT":
                if "<USER_REQUEST>" in content:
                    content = content.split("<USER_REQUEST>", 1)[1].split("</USER_REQUEST>", 1)[0].strip()
                elif not content or content.startswith("<SYSTEM_MESSAGE>"):
                    continue
            tool_names = [tc.get("name", "") for tc in (obj.get("tool_calls") or []) if isinstance(tc, dict)]
            if not content and not tool_names:
                continue
            parsed_steps.append(
                {
                    "line": idx,
                    "type": step_type,
                    "content": content,
                    "tools": tool_names,
                    "createdAt": obj.get("created_at", ""),
                    "status": obj.get("status", ""),
                }
            )
        except Exception:
            continue

    return {"id": safe_id, "totalLines": total, "steps": parsed_steps}


def invoke_agent_api(args_list: List[str]) -> Dict[str, Any]:
    ls_bin = find_language_server_bin()
    if not ls_bin:
        return {"ok": False, "error": "未找到本机 language_server.exe，请设置环境变量 AGY_LANGUAGE_SERVER_BIN"}

    cmd = [ls_bin, "agentapi"] + args_list
    try:
        proc = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=25,
        )
        out = (proc.stdout or "").strip()
        err = (proc.stderr or "").strip()
        return {
            "ok": proc.returncode == 0,
            "code": proc.returncode,
            "stdout": out,
            "stderr": err,
        }
    except Exception as exc:
        return {"ok": False, "error": str(exc)}


MOBILE_WEB_HTML = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no, viewport-fit=cover" />
<title>Antigravity Local Direct</title>
<style>
  :root {
    --bg: #0f172a;
    --card: #1e293b;
    --border: #334155;
    --text: #f8fafc;
    --muted: #94a3b8;
    --accent: #3b82f6;
    --green: #4ade80;
  }
  * { box-sizing: border-box; margin: 0; padding: 0; -webkit-tap-highlight-color: transparent; }
  body {
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    background: var(--bg);
    color: var(--text);
    height: 100dvh;
    display: flex;
    flex-direction: column;
    overflow: hidden;
  }
  header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 12px 14px;
    background: rgba(15, 23, 42, 0.95);
    border-bottom: 1px solid var(--border);
    z-index: 10;
  }
  .brand { display: flex; align-items: center; gap: 8px; font-weight: 700; font-size: 15px; }
  .badge {
    font-size: 11px;
    padding: 2px 8px;
    border-radius: 999px;
    background: rgba(74, 222, 128, 0.14);
    color: var(--green);
    border: 1px solid rgba(74, 222, 128, 0.35);
  }
  .btn-sm {
    background: var(--card);
    color: var(--text);
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 6px 10px;
    font-size: 12px;
    cursor: pointer;
  }
  .btn-primary { background: var(--accent); border-color: var(--accent); color: #fff; font-weight: 600; }
  #drawer {
    position: fixed;
    inset: 0;
    background: rgba(2, 6, 23, 0.72);
    z-index: 50;
    display: none;
  }
  #drawer.open { display: flex; }
  .drawer-panel {
    width: 84%;
    max-width: 340px;
    background: var(--bg);
    border-right: 1px solid var(--border);
    height: 100%;
    display: flex;
    flex-direction: column;
  }
  .drawer-head {
    padding: 14px;
    border-bottom: 1px solid var(--border);
    display: flex;
    justify-content: space-between;
    align-items: center;
  }
  .conv-list { flex: 1; overflow-y: auto; padding: 8px; }
  .conv-item {
    padding: 11px 12px;
    border-radius: 10px;
    margin-bottom: 6px;
    background: var(--card);
    border: 1px solid transparent;
    cursor: pointer;
  }
  .conv-item.active { border-color: var(--accent); background: rgba(59, 130, 246, 0.14); }
  .conv-title { font-size: 13.5px; font-weight: 600; margin-bottom: 4px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .conv-sub { font-size: 11.5px; color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  #messages {
    flex: 1;
    overflow-y: auto;
    padding: 14px;
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  .msg {
    max-width: 92%;
    padding: 11px 13px;
    border-radius: 12px;
    font-size: 14px;
    line-height: 1.55;
    white-space: pre-wrap;
    word-break: break-word;
  }
  .msg.user {
    align-self: flex-end;
    background: #2563eb;
    color: #fff;
    border-bottom-right-radius: 4px;
  }
  .msg.agent {
    align-self: flex-start;
    background: var(--card);
    border: 1px solid var(--border);
    border-bottom-left-radius: 4px;
  }
  .tools-pill {
    display: inline-block;
    font-size: 11px;
    color: #93c5fd;
    background: rgba(37, 99, 235, 0.16);
    border: 1px solid rgba(59, 130, 246, 0.3);
    padding: 2px 7px;
    border-radius: 6px;
    margin-bottom: 6px;
  }
  footer {
    padding: 10px 12px calc(10px + env(safe-area-inset-bottom));
    background: var(--bg);
    border-top: 1px solid var(--border);
    display: flex;
    gap: 8px;
    align-items: flex-end;
  }
  textarea {
    flex: 1;
    background: var(--card);
    color: var(--text);
    border: 1px solid var(--border);
    border-radius: 10px;
    padding: 10px 12px;
    font-size: 14px;
    max-height: 120px;
    min-height: 42px;
    resize: none;
    outline: none;
  }
  textarea:focus { border-color: var(--accent); }
  .empty-tip { color: var(--muted); text-align: center; margin-top: 28vh; font-size: 13.5px; line-height: 1.7; }
</style>
</head>
<body>
<header>
  <div class="brand">
    <button class="btn-sm" onclick="toggleDrawer(true)">☰ 会话</button>
    <span id="curTitle">本地极速直连</span>
  </div>
  <div style="display:flex;align-items:center;gap:6px;">
    <span class="badge" id="rttBadge">LAN &lt;2ms</span>
    <button class="btn-sm btn-primary" onclick="startNewConv()">＋ 新对话</button>
  </div>
</header>

<div id="drawer" role="dialog" aria-modal="true" onclick="if(event.target===this)toggleDrawer(false)">
  <div class="drawer-panel">
    <div class="drawer-head">
      <strong>本机实时会话列表</strong>
      <button class="btn-sm" aria-label="关闭" onclick="toggleDrawer(false)">✕</button>
    </div>
    <div class="conv-list" id="convList"></div>
  </div>
</div>

<main id="messages">
  <div class="empty-tip">已直连本机 Antigravity 引擎（零外网中转）<br/>点击左上角「☰ 会话」接管任意任务，或直接下方输入开启新对话</div>
</main>

<footer>
  <textarea id="promptInput" rows="1" placeholder="输入指令直发本机 Antigravity..."></textarea>
  <button class="btn-sm btn-primary" style="height:42px;padding:0 16px;" onclick="sendPrompt()">发送</button>
</footer>

<script>
let currentConvId = localStorage.getItem('agy_local_conv_id') || '';
let loadedLine = 0;

function toggleDrawer(open) {
  const el = document.getElementById('drawer');
  if (open) { el.classList.add('open'); loadConvList(); }
  else { el.classList.remove('open'); }
}

document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape') toggleDrawer(false);
});

async function measurePing() {
  const t0 = performance.now();
  try {
    const r = await fetch('/api/ping?_=' + Date.now(), { cache: 'no-store' });
    if (r.ok) {
      const ms = Math.max(1, Math.round(performance.now() - t0));
      document.getElementById('rttBadge').textContent = ms + ' ms 直连';
    }
  } catch (e) {
    document.getElementById('rttBadge').textContent = '重连中...';
  }
}

async function loadConvList() {
  try {
    const r = await fetch('/api/conversations', { cache: 'no-store' });
    const data = await r.json();
    const box = document.getElementById('convList');
    box.innerHTML = '';
    (data.items || []).forEach(item => {
      const div = document.createElement('div');
      div.className = 'conv-item' + (item.id === currentConvId ? ' active' : '');
      div.innerHTML = '<div class="conv-title"></div><div class="conv-sub"></div>';
      div.children[0].textContent = item.title || item.id;
      div.children[1].textContent = (item.snippet || '') + ' · ' + item.steps + ' steps';
      div.onclick = () => selectConv(item.id, item.title);
      box.appendChild(div);
    });
    if (!currentConvId && data.items && data.items.length > 0) {
      selectConv(data.items[0].id, data.items[0].title);
    }
  } catch (e) {}
}

function selectConv(id, title) {
  currentConvId = id;
  localStorage.setItem('agy_local_conv_id', id);
  loadedLine = 0;
  document.getElementById('curTitle').textContent = (title || id).slice(0, 16);
  document.getElementById('messages').innerHTML = '';
  toggleDrawer(false);
  pollMessages();
}

function startNewConv() {
  currentConvId = '';
  localStorage.removeItem('agy_local_conv_id');
  loadedLine = 0;
  document.getElementById('curTitle').textContent = '新建本机对话';
  document.getElementById('messages').innerHTML = '<div class="empty-tip">在下方输入内容，将在本机立即拉起新 Antigravity 会话</div>';
  document.getElementById('promptInput').focus();
}

async function pollMessages() {
  if (!currentConvId) return;
  try {
    const r = await fetch('/api/conversation/' + encodeURIComponent(currentConvId) + '?since=' + loadedLine, { cache: 'no-store' });
    const data = await r.json();
    if (data.steps && data.steps.length > 0) {
      const box = document.getElementById('messages');
      const nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 120;
      data.steps.forEach(s => {
        const div = document.createElement('div');
        div.className = 'msg ' + (s.type === 'USER_INPUT' ? 'user' : 'agent');
        if (s.tools && s.tools.length > 0) {
          const pill = document.createElement('div');
          pill.className = 'tools-pill';
          pill.textContent = '🔧 ' + s.tools.join(', ');
          div.appendChild(pill);
          div.appendChild(document.createElement('br'));
        }
        const span = document.createElement('span');
        span.textContent = s.content || '';
        div.appendChild(span);
        box.appendChild(div);
      });
      loadedLine = data.totalLines;
      if (nearBottom || loadedLine <= 20) box.scrollTop = box.scrollHeight;
    } else if (typeof data.totalLines === 'number') {
      loadedLine = data.totalLines;
    }
  } catch (e) {}
}

async function sendPrompt() {
  const input = document.getElementById('promptInput');
  const text = input.value.trim();
  if (!text) return;
  input.value = '';

  const box = document.getElementById('messages');
  if (!currentConvId) box.innerHTML = '';
  const optimistic = document.createElement('div');
  optimistic.className = 'msg user';
  optimistic.textContent = text;
  box.appendChild(optimistic);
  box.scrollTop = box.scrollHeight;

  try {
    if (currentConvId) {
      await fetch('/api/send', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id: currentConvId, message: text })
      });
    } else {
      const r = await fetch('/api/new', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ prompt: text })
      });
      const res = await r.json();
      if (res.conversationId) {
        currentConvId = res.conversationId;
        localStorage.setItem('agy_local_conv_id', currentConvId);
        document.getElementById('curTitle').textContent = text.slice(0, 16);
      } else {
        setTimeout(loadConvList, 1500);
      }
    }
  } catch (e) {}
}

loadConvList();
measurePing();
setInterval(pollMessages, 1200);
setInterval(measurePing, 8000);
</script>
</body>
</html>
"""


class BridgeRequestHandler(BaseHTTPRequestHandler):
    auth_token: Optional[str] = None

    def log_message(self, fmt: str, *args: Any) -> None:
        return

    def _send_cors_headers(self) -> None:
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, HEAD, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Bridge-Token")
        self.send_header("Cache-Control", "no-store")

    def _check_auth(self) -> bool:
        if not self.auth_token:
            return True
        parsed = urllib.parse.urlparse(self.path)
        qs = urllib.parse.parse_qs(parsed.query)
        header_tok = self.headers.get("X-Bridge-Token") or ""
        query_tok = (qs.get("token") or [""])[0]
        return header_tok == self.auth_token or query_tok == self.auth_token

    def _send_json(self, payload: Any, status: int = HTTPStatus.OK) -> None:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self._send_cors_headers()
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(raw)

    def do_OPTIONS(self) -> None:
        self.send_response(HTTPStatus.NO_CONTENT)
        self._send_cors_headers()
        self.end_headers()

    def do_HEAD(self) -> None:
        self.do_GET()

    def do_GET(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        route = parsed.path

        if route in ("/api/ping", "/favicon.ico"):
            self._send_json(
                {
                    "ok": True,
                    "service": "antigravity-local-bridge",
                    "version": BRIDGE_VERSION,
                    "hostname": platform.node(),
                    "ips": get_local_ipv4_addresses(),
                }
            )
            return

        if not self._check_auth():
            self._send_json({"ok": False, "error": "Unauthorized"}, HTTPStatus.UNAUTHORIZED)
            return

        if route == "/" or route == "/index.html":
            raw = MOBILE_WEB_HTML.encode("utf-8")
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self._send_cors_headers()
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(raw)
            return

        if route == "/api/conversations":
            self._send_json({"ok": True, "items": list_conversations()})
            return

        if route.startswith("/api/conversation/"):
            conv_id = urllib.parse.unquote(route.split("/api/conversation/", 1)[1])
            qs = urllib.parse.parse_qs(parsed.query)
            try:
                since = int((qs.get("since") or ["0"])[0])
            except ValueError:
                since = 0
            self._send_json(read_conversation_steps(conv_id, since))
            return

        self._send_json({"ok": False, "error": "Not found"}, HTTPStatus.NOT_FOUND)

    def do_POST(self) -> None:
        if not self._check_auth():
            self._send_json({"ok": False, "error": "Unauthorized"}, HTTPStatus.UNAUTHORIZED)
            return

        parsed = urllib.parse.urlparse(self.path)
        length = int(self.headers.get("Content-Length") or "0")
        raw_body = self.rfile.read(length) if length > 0 else b"{}"
        try:
            body = json.loads(raw_body.decode("utf-8", errors="replace"))
        except Exception:
            body = {}

        if parsed.path == "/api/send":
            conv_id = str(body.get("id") or "").strip()
            msg = str(body.get("message") or "").strip()
            if not conv_id or not msg:
                self._send_json({"ok": False, "error": "id and message required"}, HTTPStatus.BAD_REQUEST)
                return
            res = invoke_agent_api(["send-message", conv_id, msg])
            self._send_json(res)
            return

        if parsed.path == "/api/new":
            prompt = str(body.get("prompt") or "").strip()
            model = str(body.get("model") or "").strip()
            if not prompt:
                self._send_json({"ok": False, "error": "prompt required"}, HTTPStatus.BAD_REQUEST)
                return
            args = ["new-conversation"]
            if model:
                args.append(f"--model={model}")
            args.append(prompt)
            res = invoke_agent_api(args)
            conv_id = ""
            stdout_text = res.get("stdout") or ""
            for token in stdout_text.split():
                if len(token) == 36 and token.count("-") == 4:
                    conv_id = token.strip()
                    break
            res["conversationId"] = conv_id
            self._send_json(res)
            return

        self._send_json({"ok": False, "error": "Not found"}, HTTPStatus.NOT_FOUND)


def start_adb_reverse_watcher(port: int, stop_event: threading.Event) -> None:
    adb_bin = shutil.which("adb") or shutil.which("adb.exe")
    if not adb_bin:
        return

    forwarded_serials = set()
    while not stop_event.is_set():
        try:
            proc = subprocess.run(
                [adb_bin, "devices"],
                capture_output=True,
                text=True,
                timeout=4,
            )
            current_serials = set()
            for line in (proc.stdout or "").splitlines()[1:]:
                parts = line.strip().split()
                if len(parts) >= 2 and parts[1] == "device":
                    current_serials.add(parts[0])

            for serial in current_serials - forwarded_serials:
                subprocess.run(
                    [adb_bin, "-s", serial, "reverse", f"tcp:{port}", f"tcp:{port}"],
                    capture_output=True,
                    timeout=4,
                )
            forwarded_serials = current_serials
        except Exception:
            pass
        stop_event.wait(5.0)


def main() -> None:
    parser = argparse.ArgumentParser(description="Antigravity PC Local Remote Bridge")
    parser.add_argument("--host", default="0.0.0.0", help="Bind host (default: 0.0.0.0)")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"Bind port (default: {DEFAULT_PORT})")
    parser.add_argument("--token", default="", help="Optional access token")
    args = parser.parse_args()

    BridgeRequestHandler.auth_token = args.token.strip() or None

    stop_event = threading.Event()
    adb_thread = threading.Thread(
        target=start_adb_reverse_watcher,
        args=(args.port, stop_event),
        daemon=True,
    )
    adb_thread.start()

    server = ThreadingHTTPServer((args.host, args.port), BridgeRequestHandler)
    ips = get_local_ipv4_addresses()

    print("=" * 62)
    print(f" Antigravity Local Remote Bridge v{BRIDGE_VERSION} Started")
    print("=" * 62)
    print(f" [USB / ADB Tunnel]  http://127.0.0.1:{args.port}  (auto `adb reverse`)")
    for ip in ips:
        print(f" [LAN / VPN Direct]  http://{ip}:{args.port}")
    print("=" * 62)
    print(" Tip: Open Antigravity Mobile App -> 3-Finger Tap -> Scan Local")
    sys.stdout.flush()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        stop_event.set()
        server.server_close()


if __name__ == "__main__":
    main()
