# -*- coding: utf-8 -*-
"""Ephemeral local mock external servers (upstream HTTP/CONNECT proxy, mock cloud, idle TCP echo)."""

import http.server
import json
import re
import socket
import socketserver
import sys
import threading
import time
import urllib.parse
from typing import Any, Callable, Dict, List, Optional, Tuple

sys.dont_write_bytecode = True


def _pump_one_way(src: socket.socket, dst: socket.socket) -> None:
    try:
        while True:
            data = src.recv(65536)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except OSError:
            pass


def _splice(a: socket.socket, b: socket.socket) -> None:
    a.settimeout(None)
    b.settimeout(None)
    t = threading.Thread(target=_pump_one_way, args=(a, b), daemon=True)
    t.start()
    _pump_one_way(b, a)
    t.join(timeout=2.0)
    for s in (a, b):
        try:
            s.close()
        except OSError:
            pass


class _ThreadingHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    allow_reuse_address = True
    daemon_threads = True


class MockCloudServer:
    """Simulates external cloud endpoints (slow baseline, /u/N/ 302 bounce, AccountChooser, SSE idle)."""

    def __init__(self, slow_delay_sec: float = 2.1, sse_idle_sec: float = 6.8) -> None:
        self.slow_delay_sec = slow_delay_sec
        self.sse_idle_sec = sse_idle_sec
        self._lock = threading.Lock()
        self.requests_log: List[Tuple[str, str]] = []
        self._server: Optional[_ThreadingHTTPServer] = None
        self._thread: Optional[threading.Thread] = None
        self.port: int = 0

    def start(self) -> int:
        parent = self

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, fmt: str, *args: Any) -> None:
                return

            def _record(self, method: str) -> None:
                with parent._lock:
                    parent.requests_log.append((method, self.path))

            def _send_bytes(self, status: int, content_type: str, body: bytes, extra_headers: Optional[Dict[str, str]] = None) -> None:
                self.send_response(status)
                self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Connection", "close")
                if extra_headers:
                    for k, v in extra_headers.items():
                        self.send_header(k, v)
                self.end_headers()
                if self.command != "HEAD" and body:
                    self.wfile.write(body)

            def do_HEAD(self) -> None:
                self._handle("HEAD")

            def do_GET(self) -> None:
                self._handle("GET")

            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length > 0:
                    self.rfile.read(length)
                self._handle("POST")

            def _handle(self, method: str) -> None:
                self._record(method)
                parsed = urllib.parse.urlparse(self.path)
                path = parsed.path
                qs = urllib.parse.parse_qs(parsed.query)

                if path in ("/slow/tasks", "/v1beta1/tasks"):
                    time.sleep(parent.slow_delay_sec)
                    payload = json.dumps({"ok": True, "source": "cloud", "items": [{"id": "cloud-1", "title": "Cloud Task"}]}).encode("utf-8")
                    self._send_bytes(200, "application/json", payload)
                    return

                if path == "/fast/tasks":
                    payload = json.dumps({"ok": True, "source": "cloud-fast", "items": [{"id": "cloud-1"}]}).encode("utf-8")
                    self._send_bytes(200, "application/json", payload)
                    return

                m_slash = re.match(r"^/u/(\d+)/$", path)
                if m_slash:
                    # Simulate antigravity.google.com 302 bounce on /u/N/
                    self._send_bytes(302, "text/plain", b"Found", {"Location": "/"})
                    return

                m_exact = re.match(r"^/u/(\d+)$", path)
                if m_exact:
                    idx = m_exact.group(1)
                    body = f"<html><body>Portal /u/{idx}</body></html>".encode("utf-8")
                    self._send_bytes(200, "text/html; charset=utf-8", body)
                    return

                if path in ("/signin/AccountChooser", "/v3/signin/AccountChooser", "/ServiceLogin"):
                    payload = json.dumps({
                        "ok": True,
                        "endpoint": path,
                        "authuser": qs.get("authuser", [""])[0],
                        "continue": qs.get("continue", [""])[0],
                        "flowName": qs.get("flowName", [""])[0],
                        "hl": qs.get("hl", [""])[0],
                        "service": qs.get("service", [""])[0],
                    }).encode("utf-8")
                    self._send_bytes(200, "application/json", payload)
                    return

                if path == "/sse/idle":
                    delay = float(qs.get("delay", [str(parent.sse_idle_sec)])[0])
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream")
                    self.send_header("Cache-Control", "no-cache")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.wfile.write(b'data: {"status":"open"}\n\n')
                    self.wfile.flush()
                    time.sleep(delay)
                    try:
                        self.wfile.write(b'event: done\ndata: {"status":"survived"}\n\n')
                        self.wfile.flush()
                    except OSError:
                        pass
                    return

                if path == "/error/502":
                    self._send_bytes(502, "text/plain", b"Bad Gateway")
                    return

                if path == "/error/bad-json":
                    self._send_bytes(200, "application/json", b"{corrupt_json_payload")
                    return

                if path == "/asset/zero":
                    self._send_bytes(200, "application/javascript", b"")
                    return

                if path == "/asset/404":
                    self._send_bytes(404, "text/plain", b"Not Found")
                    return

                authuser = qs.get("authuser", ["0"])[0]
                self._send_bytes(200, "text/html; charset=utf-8", f"<html><body>Root authuser={authuser}</body></html>".encode("utf-8"))

        self._server = _ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = int(self._server.server_address[1])
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        return self.port

    def stop(self) -> None:
        if self._server is not None:
            self._server.shutdown()
            self._server.server_close()
            self._server = None
        if self._thread is not None:
            self._thread.join(timeout=2.0)
            self._thread = None

    def __enter__(self) -> "MockCloudServer":
        self.start()
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.stop()


class _ThreadingTCPServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True


class MockUpstreamHttpProxy:
    """Ephemeral HTTP + CONNECT proxy recording all requests routed through it."""

    def __init__(self, connect_alias_host: Optional[Tuple[str, Tuple[str, int]]] = None) -> None:
        self.connect_alias_host = connect_alias_host
        self._lock = threading.Lock()
        self.connect_requests: List[str] = []
        self.http_requests: List[str] = []
        self._server: Optional[_ThreadingTCPServer] = None
        self._thread: Optional[threading.Thread] = None
        self.port: int = 0

    def snapshot_counts(self) -> Tuple[int, int]:
        with self._lock:
            return len(self.connect_requests), len(self.http_requests)

    def start(self) -> int:
        parent = self

        class ProxyHandler(socketserver.BaseRequestHandler):
            def handle(self) -> None:
                client = self.request
                client.settimeout(8.0)
                buf = b""
                try:
                    while b"\r\n\r\n" not in buf and len(buf) < 32768:
                        chunk = client.recv(4096)
                        if not chunk:
                            return
                        buf += chunk
                except OSError:
                    return

                first_end = buf.find(b"\r\n")
                if first_end <= 0:
                    return
                first_line = buf[:first_end].decode("latin-1", errors="replace")
                parts = first_line.split()
                if len(parts) < 2:
                    return
                method, target = parts[0].upper(), parts[1]

                if method == "CONNECT":
                    with parent._lock:
                        parent.connect_requests.append(target)
                    if ":" in target:
                        h, p_s = target.rsplit(":", 1)
                        p = int(p_s) if p_s.isdigit() else 443
                    else:
                        h, p = target, 443

                    if parent.connect_alias_host and h == parent.connect_alias_host[0]:
                        h, p = parent.connect_alias_host[1]

                    try:
                        rem = socket.create_connection((h, p), timeout=5.0)
                    except OSError:
                        try:
                            client.sendall(b"HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n")
                        except OSError:
                            pass
                        return

                    hdr_end = buf.find(b"\r\n\r\n") + 4
                    leftover = buf[hdr_end:]
                    client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                    if leftover:
                        rem.sendall(leftover)
                    _splice(client, rem)
                    return

                if target.startswith("http://"):
                    with parent._lock:
                        parent.http_requests.append(target)
                    without = target[7:]
                    slash_idx = without.find("/")
                    auth = without if slash_idx == -1 else without[:slash_idx]
                    path_part = "/" if slash_idx == -1 else without[slash_idx:]
                    if ":" in auth:
                        h, p_s = auth.rsplit(":", 1)
                        p = int(p_s) if p_s.isdigit() else 80
                    else:
                        h, p = auth, 80
                    try:
                        rem = socket.create_connection((h, p), timeout=5.0)
                        rewritten = f"{method} {path_part} HTTP/1.1".encode("latin-1")
                        rem.sendall(rewritten + buf[first_end:])
                        _splice(client, rem)
                    except OSError:
                        try:
                            client.sendall(b"HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n")
                        except OSError:
                            pass

        self._server = _ThreadingTCPServer(("127.0.0.1", 0), ProxyHandler)
        self.port = int(self._server.server_address[1])
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        return self.port

    def stop(self) -> None:
        if self._server is not None:
            self._server.shutdown()
            self._server.server_close()
            self._server = None
        if self._thread is not None:
            self._thread.join(timeout=2.0)
            self._thread = None

    def __enter__(self) -> "MockUpstreamHttpProxy":
        self.start()
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.stop()


class LocalTcpEchoAndIdleServer:
    """Ephemeral TCP server testing immediate echo and >=6.5s idle survival across tunnels."""

    def __init__(self, idle_sec: float = 0.0) -> None:
        self.idle_sec = idle_sec
        self._server: Optional[_ThreadingTCPServer] = None
        self._thread: Optional[threading.Thread] = None
        self.port: int = 0
        self.connections_accepted: int = 0
        self._lock = threading.Lock()

    def start(self) -> int:
        parent = self

        class EchoHandler(socketserver.BaseRequestHandler):
            def handle(self) -> None:
                with parent._lock:
                    parent.connections_accepted += 1
                sock = self.request
                sock.settimeout(15.0)
                try:
                    data = sock.recv(1024)
                    if not data:
                        return
                    sock.sendall(b"PRE_IDLE:" + data)
                    if parent.idle_sec > 0.0:
                        time.sleep(parent.idle_sec)
                        sock.sendall(b"POST_IDLE_OK\n")
                except OSError:
                    pass

        self._server = _ThreadingTCPServer(("127.0.0.1", 0), EchoHandler)
        self.port = int(self._server.server_address[1])
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        return self.port

    def stop(self) -> None:
        if self._server is not None:
            self._server.shutdown()
            self._server.server_close()
            self._server = None
        if self._thread is not None:
            self._thread.join(timeout=2.0)
            self._thread = None

    def __enter__(self) -> "LocalTcpEchoAndIdleServer":
        self.start()
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.stop()
