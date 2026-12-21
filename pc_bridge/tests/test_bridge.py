from datetime import datetime, timezone
import hashlib
import http.client
import json
import os
import socket
import socketserver
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple
from unittest import mock

BRIDGE_DIR = Path(__file__).resolve().parent.parent
if str(BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(BRIDGE_DIR))

import antigravity_local_bridge as bridge  # noqa: E402


class _ThreadingTestTCPServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True


class _MockEchoHandler(socketserver.BaseRequestHandler):
    def handle(self) -> None:
        mode = getattr(self.server, "mode", "echo")
        delay_sec = getattr(self.server, "delay_sec", 0.0)
        sock = self.request
        sock.settimeout(15.0)
        try:
            if mode == "eof_ack":
                chunks: List[bytes] = []
                while True:
                    data = sock.recv(4096)
                    if not data:
                        break
                    chunks.append(data)
                received = b"".join(chunks)
                sock.sendall(b"EOF_ACK:" + received)
                return

            if mode == "http_sse":
                req_buf = b""
                while b"\r\n\r\n" not in req_buf:
                    chunk = sock.recv(4096)
                    if not chunk:
                        return
                    req_buf += chunk
                first_line = req_buf.split(b"\r\n", 1)[0].decode("latin-1", errors="replace")
                sock.sendall(
                    b"HTTP/1.1 200 OK\r\n"
                    b"Content-Type: text/plain\r\n"
                    b"Connection: close\r\n\r\n"
                    b"CHUNK1:" + first_line.encode("latin-1") + b"\n"
                )
                if delay_sec > 0:
                    time.sleep(delay_sec)
                sock.sendall(b"CHUNK2:AFTER_IDLE\n")
                return

            while True:
                data = sock.recv(4096)
                if not data:
                    break
                sock.sendall(b"ECHO:" + data)
        except OSError:
            pass
        finally:
            try:
                sock.close()
            except OSError:
                pass


class _MockUpstreamProxyHandler(socketserver.BaseRequestHandler):
    def handle(self) -> None:
        client = self.request
        client.settimeout(15.0)
        target_addr: Tuple[str, int] = getattr(self.server, "forward_target")
        try:
            buf = b""
            while b"\r\n\r\n" not in buf and len(buf) < 32768:
                chunk = client.recv(4096)
                if not chunk:
                    return
                buf += chunk
            first_line = buf.split(b"\r\n", 1)[0].decode("latin-1", errors="replace")
            self.server.seen_requests.append(first_line)

            upstream = socket.create_connection(target_addr, timeout=10.0)
            upstream.settimeout(None)
            client.settimeout(None)
            if first_line.upper().startswith("CONNECT "):
                client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                leftover = buf[buf.find(b"\r\n\r\n") + 4 :]
                if leftover:
                    upstream.sendall(leftover)
            else:
                upstream.sendall(buf)

            def _pump(src: socket.socket, dst: socket.socket) -> None:
                try:
                    while True:
                        d = src.recv(65536)
                        if not d:
                            break
                        dst.sendall(d)
                except OSError:
                    pass
                finally:
                    try:
                        dst.shutdown(socket.SHUT_WR)
                    except OSError:
                        pass

            t = threading.Thread(target=_pump, args=(client, upstream), daemon=True)
            t.start()
            _pump(upstream, client)
            t.join(timeout=2.0)
            upstream.close()
        except OSError:
            pass
        finally:
            try:
                client.close()
            except OSError:
                pass


def _start_server(srv: _ThreadingTestTCPServer) -> int:
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    return srv.server_address[1]


def _stop_server(srv: _ThreadingTestTCPServer) -> None:
    try:
        srv.shutdown()
    except Exception:
        pass
    try:
        srv.server_close()
    except Exception:
        pass


def _recv_exact_http_headers(sock: socket.socket) -> Tuple[bytes, bytes]:
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = sock.recv(4096)
        if not chunk:
            break
        buf += chunk
    if b"\r\n\r\n" in buf:
        idx = buf.find(b"\r\n\r\n") + 4
        return buf[:idx], buf[idx:]
    return buf, b""


def _create_sample_summaries_db(db_path: Path, wal_mode: bool = True) -> None:
    conn = sqlite3.connect(str(db_path))
    if wal_mode:
        conn.execute("PRAGMA journal_mode = WAL")
    conn.execute(
        """
        CREATE TABLE conversation_summaries (
            conversation_id TEXT PRIMARY KEY,
            title TEXT NOT NULL DEFAULT "",
            preview TEXT NOT NULL DEFAULT "",
            step_count INTEGER NOT NULL DEFAULT 0,
            last_modified_time DATETIME NOT NULL,
            workspace_uris TEXT NOT NULL DEFAULT "",
            status TEXT NOT NULL DEFAULT "",
            source TEXT NOT NULL DEFAULT "",
            project_id TEXT NOT NULL DEFAULT "",
            agent_name TEXT NOT NULL DEFAULT "",
            parent_conversation_id TEXT NOT NULL DEFAULT "",
            nesting_depth INTEGER NOT NULL DEFAULT 0,
            battle_id TEXT NOT NULL DEFAULT "",
            winning_conversation_id TEXT NOT NULL DEFAULT "",
            not_fully_idle NUMERIC NOT NULL DEFAULT false,
            killed NUMERIC NOT NULL DEFAULT false,
            last_user_input_time DATETIME NOT NULL DEFAULT "",
            last_user_input_step_index INTEGER NOT NULL DEFAULT -1,
            app_data_dir TEXT NOT NULL DEFAULT "",
            raw_summary BLOB,
            group_id TEXT NOT NULL DEFAULT ""
        )
        """
    )
    conn.commit()
    conn.close()


class BridgeTestCase(unittest.TestCase):
    def setUp(self) -> None:
        bridge.reset_runtime_caches_for_test()
        self.tmpdir = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmpdir.cleanup)
        self.tmp_path = Path(self.tmpdir.name)
        self.brain_dir = self.tmp_path / "brain"
        self.brain_dir.mkdir(parents=True, exist_ok=True)
        self.db_path = self.tmp_path / "conversation_summaries.db"
        self.repo_root = self.tmp_path / "repo"
        self.repo_root.mkdir(parents=True, exist_ok=True)

        self.patchers = [
            mock.patch.object(bridge, "_get_brain_dir", return_value=self.brain_dir),
            mock.patch.object(bridge, "_get_summaries_db_path", return_value=self.db_path),
            mock.patch.object(bridge, "get_repo_root", return_value=self.repo_root),
            mock.patch.object(bridge, "detect_pc_upstream_proxy", return_value=None),
        ]
        for p in self.patchers:
            p.start()
            self.addCleanup(p.stop)

        self.server = bridge.create_http_server("127.0.0.1", 0)
        self.port = self.server.server_address[1]
        self.server_thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.server_thread.start()
        self.addCleanup(self._cleanup_bridge_server)

    def _cleanup_bridge_server(self) -> None:
        _stop_server(self.server)
        bridge.reset_runtime_caches_for_test()

    def _http_request(self, method: str, path: str, headers: Optional[Dict[str, str]] = None) -> Tuple[int, Dict[str, str], bytes]:
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5.0)
        try:
            conn.request(method, path, headers=headers or {})
            resp = conn.getresponse()
            body = resp.read()
            hdrs = {k.lower(): v for k, v in resp.getheaders()}
            return resp.status, hdrs, body
        finally:
            conn.close()


class TestBridgeF1IdleTunnel(BridgeTestCase):
    def test_f1_connect_via_upstream_survives_idle_over_7s(self) -> None:
        echo_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _MockEchoHandler)
        echo_port = _start_server(echo_srv)
        self.addCleanup(_stop_server, echo_srv)

        proxy_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _MockUpstreamProxyHandler)
        proxy_srv.forward_target = ("127.0.0.1", echo_port)
        proxy_srv.seen_requests = []
        proxy_port = _start_server(proxy_srv)
        self.addCleanup(_stop_server, proxy_srv)

        with mock.patch.object(bridge, "detect_pc_upstream_proxy", return_value=("127.0.0.1", proxy_port)):
            with socket.create_connection(("127.0.0.1", self.port), timeout=15.0) as sock:
                sock.sendall(b"CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
                hdr, rest = _recv_exact_http_headers(sock)
                self.assertIn(b"200 Connection Established", hdr)
                sock.sendall(b"HELLO_1")
                reply1 = rest + sock.recv(4096)
                self.assertEqual(reply1, b"ECHO:HELLO_1")

                # Must survive past the old 6.0s up_sock timeout with zero traffic
                time.sleep(7.2)

                sock.sendall(b"HELLO_2")
                reply2 = sock.recv(4096)
                self.assertEqual(reply2, b"ECHO:HELLO_2")

        time.sleep(0.1)
        self.assertEqual(proxy_srv.seen_requests, ["CONNECT example.com:443 HTTP/1.1"])
        self.assertEqual(bridge.get_live_traffic_stats()["activeTunnels"], 0)

    def test_f1_direct_connect_clears_socket_timeout_and_survives_idle(self) -> None:
        echo_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _MockEchoHandler)
        echo_port = _start_server(echo_srv)
        self.addCleanup(_stop_server, echo_srv)

        real_create_connection = socket.create_connection
        recorded_timeouts: List[Optional[float]] = []

        def spy_create_connection(address: Tuple[str, int], timeout: Optional[float] = None, *args: Any, **kwargs: Any) -> socket.socket:
            s = real_create_connection(address, timeout=timeout, *args, **kwargs)
            if address == ("127.0.0.1", echo_port):
                recorded_timeouts.append(s.gettimeout())
            return s

        orig_splice = bridge.splice_full_duplex
        splice_timeouts: List[Optional[float]] = []

        def spy_splice(sock_a: socket.socket, sock_b: socket.socket) -> None:
            splice_timeouts.append(sock_a.gettimeout())
            splice_timeouts.append(sock_b.gettimeout())
            orig_splice(sock_a, sock_b)

        with mock.patch("socket.create_connection", side_effect=spy_create_connection), mock.patch.object(
            bridge, "splice_full_duplex", side_effect=spy_splice
        ):
            with socket.create_connection(("127.0.0.1", self.port), timeout=15.0) as sock:
                sock.sendall(f"CONNECT 127.0.0.1:{echo_port} HTTP/1.1\r\nHost: 127.0.0.1:{echo_port}\r\n\r\n".encode("ascii"))
                hdr, rest = _recv_exact_http_headers(sock)
                self.assertIn(b"200 Connection Established", hdr)
                sock.sendall(b"DIRECT_1")
                self.assertEqual(rest + sock.recv(4096), b"ECHO:DIRECT_1")

                # Must survive past the old 8.0s rem_sock timeout
                time.sleep(8.2)

                sock.sendall(b"DIRECT_2")
                self.assertEqual(sock.recv(4096), b"ECHO:DIRECT_2")

        self.assertEqual(recorded_timeouts, [8.0])
        self.assertEqual(splice_timeouts, [None, None])
        time.sleep(0.1)
        self.assertEqual(bridge.get_live_traffic_stats()["activeTunnels"], 0)

    def test_f1_http_proxy_via_upstream_survives_idle_over_7s(self) -> None:
        sse_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _MockEchoHandler)
        sse_srv.mode = "http_sse"
        sse_srv.delay_sec = 7.2
        sse_port = _start_server(sse_srv)
        self.addCleanup(_stop_server, sse_srv)

        proxy_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _MockUpstreamProxyHandler)
        proxy_srv.forward_target = ("127.0.0.1", sse_port)
        proxy_srv.seen_requests = []
        proxy_port = _start_server(proxy_srv)
        self.addCleanup(_stop_server, proxy_srv)

        with mock.patch.object(bridge, "detect_pc_upstream_proxy", return_value=("127.0.0.1", proxy_port)):
            with socket.create_connection(("127.0.0.1", self.port), timeout=15.0) as sock:
                sock.sendall(b"GET http://example.com/sse HTTP/1.1\r\nHost: example.com\r\n\r\n")
                chunks: List[bytes] = []
                while True:
                    d = sock.recv(4096)
                    if not d:
                        break
                    chunks.append(d)
                full_resp = b"".join(chunks)

        self.assertIn(b"CHUNK1:GET http://example.com/sse HTTP/1.1", full_resp)
        self.assertIn(b"CHUNK2:AFTER_IDLE", full_resp)
        self.assertEqual(proxy_srv.seen_requests, ["GET http://example.com/sse HTTP/1.1"])

    def test_f1_half_close_shut_wr_propagates_cleanly(self) -> None:
        eof_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _MockEchoHandler)
        eof_srv.mode = "eof_ack"
        eof_port = _start_server(eof_srv)
        self.addCleanup(_stop_server, eof_srv)

        with socket.create_connection(("127.0.0.1", self.port), timeout=10.0) as sock:
            sock.sendall(f"CONNECT 127.0.0.1:{eof_port} HTTP/1.1\r\nHost: 127.0.0.1:{eof_port}\r\n\r\n".encode("ascii"))
            hdr, rest = _recv_exact_http_headers(sock)
            self.assertIn(b"200 Connection Established", hdr)
            sock.sendall(b"REQUEST_BODY")
            sock.shutdown(socket.SHUT_WR)
            received = [rest]
            while True:
                chunk = sock.recv(4096)
                if not chunk:
                    break
                received.append(chunk)
        self.assertEqual(b"".join(received), b"EOF_ACK:REQUEST_BODY")

    def test_f1_connect_unreachable_returns_502_and_resets_tunnels(self) -> None:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            s.bind(("127.0.0.1", 0))
            closed_port = s.getsockname()[1]

        with socket.create_connection(("127.0.0.1", self.port), timeout=10.0) as sock:
            sock.sendall(f"CONNECT 127.0.0.1:{closed_port} HTTP/1.1\r\nHost: 127.0.0.1:{closed_port}\r\n\r\n".encode("ascii"))
            hdr, _ = _recv_exact_http_headers(sock)
            self.assertTrue(hdr.startswith(b"HTTP/1.1 502 Bad Gateway"))
        self.assertEqual(bridge.get_live_traffic_stats()["activeTunnels"], 0)


class TestBridgeF2PrivateBypassAndIPv4(BridgeTestCase):
    def test_f2_is_private_or_local_host_rfc1918_boundaries(self) -> None:
        for host in (
            "127.0.0.1",
            "localhost",
            "::1",
            "[::1]",
            "mydevice.local",
            "10.0.0.1",
            "192.168.8.101",
            "172.16.0.1",
            "172.16.0.10",
            "172.31.255.254",
            "100.64.0.1",
            "169.254.1.1",
        ):
            self.assertTrue(bridge.is_private_or_local_host(host), msg=f"Expected private for {host}")

        for host in ("172.15.255.254", "172.32.0.1", "8.8.8.8", "antigravity.google.com", ""):
            self.assertFalse(bridge.is_private_or_local_host(host), msg=f"Expected public/false for {host}")

    def test_f2_connect_172_16_bypasses_upstream_proxy(self) -> None:
        echo_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _MockEchoHandler)
        echo_port = _start_server(echo_srv)
        self.addCleanup(_stop_server, echo_srv)

        proxy_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _MockUpstreamProxyHandler)
        proxy_srv.forward_target = ("127.0.0.1", echo_port)
        proxy_srv.seen_requests = []
        proxy_port = _start_server(proxy_srv)
        self.addCleanup(_stop_server, proxy_srv)

        real_create_connection = socket.create_connection
        direct_targets: List[Tuple[str, int]] = []

        def redirect_private_connect(address: Tuple[str, int], *args: Any, **kwargs: Any) -> socket.socket:
            host, p = address
            if host in ("172.16.0.10", "172.31.1.5"):
                direct_targets.append((host, p))
                return real_create_connection(("127.0.0.1", p), *args, **kwargs)
            return real_create_connection(address, *args, **kwargs)

        with mock.patch.object(bridge, "detect_pc_upstream_proxy", return_value=("127.0.0.1", proxy_port)), mock.patch(
            "socket.create_connection", side_effect=redirect_private_connect
        ):
            with socket.create_connection(("127.0.0.1", self.port), timeout=5.0) as sock:
                sock.sendall(f"CONNECT 172.16.0.10:{echo_port} HTTP/1.1\r\nHost: 172.16.0.10:{echo_port}\r\n\r\n".encode("ascii"))
                hdr, rest = _recv_exact_http_headers(sock)
                self.assertIn(b"200 Connection Established", hdr)
                sock.sendall(b"LAN_172")
                self.assertEqual(rest + sock.recv(4096), b"ECHO:LAN_172")
            self.assertEqual(proxy_srv.seen_requests, [])
            self.assertEqual(direct_targets, [("172.16.0.10", echo_port)])

            with socket.create_connection(("127.0.0.1", self.port), timeout=5.0) as sock:
                sock.sendall(b"CONNECT 8.8.8.8:443 HTTP/1.1\r\nHost: 8.8.8.8:443\r\n\r\n")
                hdr, _ = _recv_exact_http_headers(sock)
                self.assertIn(b"200 Connection Established", hdr)
            self.assertEqual(proxy_srv.seen_requests, ["CONNECT 8.8.8.8:443 HTTP/1.1"])

    def test_f2_http_private_172_bypasses_upstream_and_intercepts_api(self) -> None:
        sse_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _MockEchoHandler)
        sse_srv.mode = "http_sse"
        sse_srv.delay_sec = 0.0
        sse_port = _start_server(sse_srv)
        self.addCleanup(_stop_server, sse_srv)

        proxy_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _MockUpstreamProxyHandler)
        proxy_srv.forward_target = ("127.0.0.1", sse_port)
        proxy_srv.seen_requests = []
        proxy_port = _start_server(proxy_srv)
        self.addCleanup(_stop_server, proxy_srv)

        real_create_connection = socket.create_connection

        def redirect_172(address: Tuple[str, int], *args: Any, **kwargs: Any) -> socket.socket:
            host, p = address
            if host == "172.16.0.10":
                return real_create_connection(("127.0.0.1", p), *args, **kwargs)
            return real_create_connection(address, *args, **kwargs)

        with mock.patch.object(bridge, "detect_pc_upstream_proxy", return_value=("127.0.0.1", proxy_port)), mock.patch(
            "socket.create_connection", side_effect=redirect_172
        ):
            # 1. Local /api/ping via http://172.16.0.10:<bridge_port>/api/ping must be intercepted locally
            with socket.create_connection(("127.0.0.1", self.port), timeout=5.0) as sock:
                sock.sendall(f"GET http://172.16.0.10:{self.port}/api/ping HTTP/1.1\r\nHost: 172.16.0.10:{self.port}\r\n\r\n".encode("ascii"))
                chunks: List[bytes] = []
                while True:
                    d = sock.recv(4096)
                    if not d:
                        break
                    chunks.append(d)
                raw_resp = b"".join(chunks)
            self.assertIn(b"200 OK", raw_resp)
            self.assertIn(b'"ok": true', raw_resp)
            self.assertEqual(proxy_srv.seen_requests, [])

            # 2. Non-API http://172.16.0.10:<sse_port>/hello must bypass upstream proxy directly
            with socket.create_connection(("127.0.0.1", self.port), timeout=5.0) as sock:
                sock.sendall(f"GET http://172.16.0.10:{sse_port}/hello HTTP/1.1\r\nHost: 172.16.0.10:{sse_port}\r\n\r\n".encode("ascii"))
                chunks2: List[bytes] = []
                while True:
                    d = sock.recv(4096)
                    if not d:
                        break
                    chunks2.append(d)
                raw_resp2 = b"".join(chunks2)
            self.assertIn(b"CHUNK1:GET /hello HTTP/1.1", raw_resp2)
            self.assertEqual(proxy_srv.seen_requests, [])

    def test_f2_get_local_ipv4_ranks_physical_lan_before_virtual_vpn(self) -> None:
        fake_addrinfo = [
            (socket.AF_INET, socket.SOCK_STREAM, 0, "", (ip, 0))
            for ip in (
                "172.26.64.1",
                "172.19.64.1",
                "192.168.200.1",
                "192.168.56.1",
                "10.81.0.10",
                "10.11.0.35",
                "10.12.0.4",
                "169.254.1.9",
                "127.0.0.1",
                "192.168.8.101",
            )
        ]
        with mock.patch("socket.gethostname", return_value="test-host"), mock.patch(
            "socket.getaddrinfo", return_value=fake_addrinfo
        ), mock.patch.object(bridge, "_get_primary_route_ipv4", return_value="192.168.8.101"), mock.patch.object(
            bridge, "_get_windows_gateway_ips", return_value={"192.168.8.101"}
        ):
            ips = bridge.get_local_ipv4_addresses()

        self.assertGreaterEqual(len(ips), 1)
        self.assertEqual(ips[0], "192.168.8.101")
        for forbidden in ("127.0.0.1", "169.254.1.9", "172.26.64.1", "172.19.64.1", "192.168.200.1", "192.168.56.1", "10.81.0.10"):
            self.assertNotIn(forbidden, ips)

        # Fallback if only VPN TUN exists
        vpn_only = bridge.filter_and_rank_ipv4_addresses(["172.26.64.1", "10.81.0.10"], primary_ip=None, gateway_ips=set())
        self.assertEqual(vpn_only, ["10.81.0.10"])


class TestBridgeF3AdbReverse(unittest.TestCase):
    def test_f3_adb_reverse_reapplied_when_missing_from_list(self) -> None:
        state = bridge.AdbSyncState()
        calls: List[List[str]] = []
        clock = [100.0]
        reverse_list_output = [""]

        def fake_run(cmd: List[str], **kwargs: Any) -> subprocess.CompletedProcess:
            calls.append(cmd)
            if cmd[1:] == ["devices"]:
                return subprocess.CompletedProcess(
                    cmd,
                    0,
                    stdout="List of devices attached\nMEIZU20PRO\tdevice\nOFFLINE1\toffline\n",
                    stderr="",
                )
            if cmd[1:4] == ["-s", "MEIZU20PRO", "reverse"] and cmd[4] == "--list":
                return subprocess.CompletedProcess(cmd, 0, stdout=reverse_list_output[0], stderr="")
            if cmd[1:4] == ["-s", "MEIZU20PRO", "reverse"] and cmd[4] == "tcp:8765":
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
            if cmd[1:4] == ["-s", "MEIZU20PRO", "shell"]:
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
            return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

        # Tick 1: new serial + empty reverse --list -> applies reverse tcp:8765 tcp:8765
        bridge.run_adb_sync_step("adb", 8765, state, run_fn=fake_run, now_fn=lambda: clock[0])
        reverse_apply_calls = [c for c in calls if c[-2:] == ["tcp:8765", "tcp:8765"]]
        self.assertEqual(len(reverse_apply_calls), 1)
        self.assertIn("MEIZU20PRO", state.last_reverse_verified_at)
        self.assertNotIn("OFFLINE1", state.last_reverse_verified_at)

        # Tick 2 (+7s): reverse --list contains tcp:8765 -> skips re-apply
        calls.clear()
        clock[0] += 7.0
        reverse_list_output[0] = "host-13 tcp:8765 tcp:8765\n"
        bridge.run_adb_sync_step("adb", 8765, state, run_fn=fake_run, now_fn=lambda: clock[0])
        self.assertEqual([c for c in calls if c[-2:] == ["tcp:8765", "tcp:8765"]], [])

        # Tick 3 (+7s): same previously seen serial, but reverse --list is now empty -> RE-APPLIES!
        calls.clear()
        clock[0] += 7.0
        reverse_list_output[0] = ""
        bridge.run_adb_sync_step("adb", 8765, state, run_fn=fake_run, now_fn=lambda: clock[0])
        reverse_apply_calls = [c for c in calls if c[-2:] == ["tcp:8765", "tcp:8765"]]
        self.assertEqual(len(reverse_apply_calls), 1)

        # Tick 4 (+7s): reverse --list raises TimeoutExpired for one device -> does not crash watcher
        calls.clear()
        clock[0] += 7.0

        def flaky_run(cmd: List[str], **kwargs: Any) -> subprocess.CompletedProcess:
            if len(cmd) >= 5 and cmd[4] == "--list":
                raise subprocess.TimeoutExpired(cmd=cmd, timeout=3)
            return fake_run(cmd, **kwargs)

        bridge.run_adb_sync_step("adb", 8765, state, run_fn=flaky_run, now_fn=lambda: clock[0])


class TestBridgeF4Conversations(BridgeTestCase):
    def _write_transcript(self, conv_id: str, lines: List[Any]) -> Path:
        log_dir = self.brain_dir / conv_id / ".system_generated" / "logs"
        log_dir.mkdir(parents=True, exist_ok=True)
        t_path = log_dir / "transcript.jsonl"
        encoded_lines: List[str] = []
        for item in lines:
            if isinstance(item, str):
                encoded_lines.append(item)
            else:
                encoded_lines.append(json.dumps(item, ensure_ascii=False))
        t_path.write_text("\n".join(encoded_lines) + "\n", encoding="utf-8")
        return t_path

    def _seed_five_conversations(self, db_target: Optional[Path] = None) -> None:
        target_db = db_target or self.db_path
        _create_sample_summaries_db(target_db, wal_mode=True)
        conn = sqlite3.connect(str(target_db))

        def _utc_ts(hour: int) -> float:
            return datetime(2026, 12, 6, hour, 0, 0, tzinfo=timezone.utc).timestamp()

        # 1. Normal DB + JSONL
        cid1 = "11111111-1111-1111-1111-111111111111"
        conn.execute(
            "INSERT INTO conversation_summaries (conversation_id, title, preview, step_count, last_modified_time) VALUES (?, ?, ?, ?, ?)",
            (cid1, "Normal Conv Title", "Preview one", 12, "2026-12-06 10:00:00.1234567+00:00"),
        )
        t1 = self._write_transcript(
            cid1,
            [
                {"type": "USER_INPUT", "content": "<USER_REQUEST>\nHello normal\n</USER_REQUEST>", "created_at": "2026-12-06T10:00:00Z"},
                {"type": "PLANNER_RESPONSE", "content": "Reply normal", "created_at": "2026-12-06T10:00:01Z"},
            ],
        )
        os.utime(t1, (_utc_ts(10), _utc_ts(10)))

        # 2. <SYSTEM_MESSAGE> JSONL + DB title
        cid2 = "22222222-2222-2222-2222-222222222222"
        conn.execute(
            "INSERT INTO conversation_summaries (conversation_id, title, preview, step_count, last_modified_time) VALUES (?, ?, ?, ?, ?)",
            (cid2, "子代理调研报告", "System task finished", 25, "2026-12-06 11:00:00.7654321+00:00"),
        )
        t2 = self._write_transcript(
            cid2,
            [
                {"type": "SYSTEM_MESSAGE", "content": "<SYSTEM_MESSAGE>\ninternal prompt\n</SYSTEM_MESSAGE>", "created_at": "2026-12-06T11:00:00Z"},
                {"type": "USER_INPUT", "content": "<SYSTEM_MESSAGE>\n[Message] role=worker\n</SYSTEM_MESSAGE>", "created_at": "2026-12-06T11:00:01Z"},
                {"type": "PLANNER_RESPONSE", "content": "Done exploring", "created_at": "2026-12-06T11:00:02Z"},
            ],
        )
        os.utime(t2, (_utc_ts(11), _utc_ts(11)))

        # 3. Empty DB title + <USER_REQUEST> in transcript
        cid3 = "33333333-3333-3333-3333-333333333333"
        conn.execute(
            "INSERT INTO conversation_summaries (conversation_id, title, preview, step_count, last_modified_time) VALUES (?, ?, ?, ?, ?)",
            (cid3, "", "", 4, "2026-12-06 12:00:00.1111111+00:00"),
        )
        t3 = self._write_transcript(
            cid3,
            [
                {"type": "USER_INPUT", "content": "<USER_REQUEST>\nReal Prompt\n</USER_REQUEST>", "created_at": "2026-12-06T12:00:00Z"},
                {"type": "PLANNER_RESPONSE", "content": "Answer to real prompt", "created_at": "2026-12-06T12:00:01Z"},
            ],
        )
        os.utime(t3, (_utc_ts(12), _utc_ts(12)))

        # 4. DB-only row (no transcript file)
        cid4 = "44444444-4444-4444-4444-444444444444"
        conn.execute(
            "INSERT INTO conversation_summaries (conversation_id, title, preview, step_count, last_modified_time) VALUES (?, ?, ?, ?, ?)",
            (cid4, "DB Only Conversation", "No local transcript", 9, "2026-12-06 13:00:00.2222222+00:00"),
        )
        conn.commit()
        conn.close()

        # 5. JSONL-only row (newest timestamp)
        cid5 = "55555555-5555-5555-5555-555555555555"
        t5 = self._write_transcript(
            cid5,
            [
                {"type": "USER_INPUT", "content": "<USER_REQUEST>\nJSONL Only Title\n</USER_REQUEST>", "created_at": "2026-12-06T14:00:00Z"},
                {"type": "PLANNER_RESPONSE", "content": "JSONL Only Snippet", "created_at": "2026-12-06T14:00:01Z"},
            ],
        )
        os.utime(t5, (_utc_ts(14), _utc_ts(14)))

    def test_f4_conversations_list_merges_db_and_jsonl_fixes_system_titles(self) -> None:
        self._seed_five_conversations()
        status, hdrs, body = self._http_request("GET", "/api/conversations")
        self.assertEqual(status, 200)
        self.assertEqual(hdrs.get("access-control-allow-origin"), "*")
        self.assertEqual(hdrs.get("cache-control"), "no-store")
        data = json.loads(body.decode("utf-8"))
        self.assertTrue(data["ok"])
        self.assertEqual(data["source"], "db+jsonl")
        self.assertEqual(data["totalConversations"], 5)
        self.assertIsInstance(data["loadMs"], float)

        by_id = {item["id"]: item for item in data["items"]}
        self.assertEqual(set(by_id.keys()), {
            "11111111-1111-1111-1111-111111111111",
            "22222222-2222-2222-2222-222222222222",
            "33333333-3333-3333-3333-333333333333",
            "44444444-4444-4444-4444-444444444444",
            "55555555-5555-5555-5555-555555555555",
        })
        required_keys = {"id", "title", "snippet", "stepCount", "lastModifiedTime", "source", "hasTranscript"}
        for item in data["items"]:
            self.assertEqual(set(item.keys()), required_keys)

        self.assertEqual(by_id["22222222-2222-2222-2222-222222222222"]["title"], "子代理调研报告")
        self.assertEqual(by_id["33333333-3333-3333-3333-333333333333"]["title"], "Real Prompt")
        self.assertFalse(by_id["44444444-4444-4444-4444-444444444444"]["hasTranscript"])
        self.assertEqual(by_id["44444444-4444-4444-4444-444444444444"]["source"], "db")
        self.assertTrue(by_id["55555555-5555-5555-5555-555555555555"]["hasTranscript"])
        self.assertEqual(by_id["55555555-5555-5555-5555-555555555555"]["source"], "jsonl")
        self.assertEqual(by_id["55555555-5555-5555-5555-555555555555"]["stepCount"], 2)

        # Also verify non-ASCII DB path works cleanly in Python 3.8.3 SQLite URI mode
        cjk_dir = self.tmp_path / "张生非ASCII路径"
        cjk_dir.mkdir(parents=True, exist_ok=True)
        cjk_db = cjk_dir / "summaries.db"
        self._seed_five_conversations(db_target=cjk_db)
        with mock.patch.object(bridge, "_get_summaries_db_path", return_value=cjk_db):
            cjk_res = bridge.list_conversations_fast()
            self.assertEqual(cjk_res["source"], "db+jsonl")
            self.assertEqual(cjk_res["totalConversations"], 5)

    def test_f4_conversations_pagination_and_search_q(self) -> None:
        self._seed_five_conversations()
        status, _, body = self._http_request("GET", "/api/conversations?limit=2&offset=1")
        self.assertEqual(status, 200)
        page = json.loads(body.decode("utf-8"))
        self.assertEqual(page["totalConversations"], 5)
        self.assertEqual(len(page["items"]), 2)
        self.assertEqual(page["items"][0]["id"], "44444444-4444-4444-4444-444444444444")
        self.assertEqual(page["items"][1]["id"], "33333333-3333-3333-3333-333333333333")

        # CJK URL-encoded search
        status_q, _, body_q = self._http_request("GET", "/api/conversations?q=%E5%AD%90%E4%BB%A3%E7%90%86")
        self.assertEqual(status_q, 200)
        q_data = json.loads(body_q.decode("utf-8"))
        self.assertEqual(q_data["totalConversations"], 1)
        self.assertEqual(q_data["items"][0]["id"], "22222222-2222-2222-2222-222222222222")

        # Invalid query parameter returns 400 cleanly
        status_bad, _, _ = self._http_request("GET", "/api/conversations?limit=abc")
        self.assertEqual(status_bad, 400)

    def test_f4_conversations_graceful_without_db_or_with_corrupt_jsonl(self) -> None:
        cid = "66666666-6666-6666-6666-666666666666"
        self._write_transcript(
            cid,
            [
                "{not valid json",
                {"type": "USER_INPUT", "content": "<USER_REQUEST>\nRecovered Title\n</USER_REQUEST>", "created_at": "2026-12-06T15:00:00Z"},
                {"type": "PLANNER_RESPONSE", "content": "Recovered Reply", "created_at": "2026-12-06T15:00:01Z"},
            ],
        )
        status, _, body = self._http_request("GET", "/api/conversations")
        self.assertEqual(status, 200)
        data = json.loads(body.decode("utf-8"))
        self.assertTrue(data["ok"])
        self.assertEqual(data["source"], "jsonl")
        self.assertEqual(data["totalConversations"], 1)
        self.assertEqual(data["items"][0]["title"], "Recovered Title")

        # Also ensure detail endpoint handles corrupt JSONL line gracefully
        st_detail, _, detail_body = self._http_request("GET", f"/api/conversation/{cid}")
        self.assertEqual(st_detail, 200)
        detail = json.loads(detail_body.decode("utf-8"))
        self.assertTrue(detail["ok"])
        self.assertEqual(len(detail["steps"]), 2)

    def test_f4_conversation_detail_pagination_title_and_missing(self) -> None:
        self._seed_five_conversations()
        large_cid = "77777777-7777-7777-7777-777777777777"
        conn = sqlite3.connect(str(self.db_path))
        conn.execute(
            "INSERT INTO conversation_summaries (conversation_id, title, preview, step_count, last_modified_time) VALUES (?, ?, ?, ?, ?)",
            (large_cid, "Large Paginated Chat", "Long thread", 30, "2026-12-06 16:00:00.0000000+00:00"),
        )
        conn.commit()
        conn.close()

        lines = []
        for idx in range(30):
            lines.append(
                {
                    "type": "USER_INPUT" if idx % 2 == 0 else "PLANNER_RESPONSE",
                    "content": f"Step_{idx:02d}_" + ("X" * 90),
                    "created_at": f"2026-12-06T16:00:{idx:02d}Z",
                }
            )
        self._write_transcript(large_cid, lines)

        st1, _, b1 = self._http_request("GET", f"/api/conversation/{large_cid}?limitBytes=600")
        self.assertEqual(st1, 200)
        d1 = json.loads(b1.decode("utf-8"))
        for k in ("ok", "id", "title", "hasTranscript", "fileSizeKB", "nextByte", "olderEndByte", "hasOlder", "loadMs", "steps"):
            self.assertIn(k, d1)
        self.assertTrue(d1["ok"])
        self.assertEqual(d1["title"], "Large Paginated Chat")
        self.assertTrue(d1["hasOlder"])
        self.assertGreater(d1["olderEndByte"], 0)
        self.assertTrue(len(d1["steps"]) > 0)

        st2, _, b2 = self._http_request("GET", f"/api/conversation/{large_cid}?beforeByte={d1['olderEndByte']}&limitBytes=600")
        self.assertEqual(st2, 200)
        d2 = json.loads(b2.decode("utf-8"))
        self.assertTrue(d2["ok"])
        self.assertTrue(len(d2["steps"]) > 0)
        c1 = {s["content"] for s in d1["steps"]}
        c2 = {s["content"] for s in d2["steps"]}
        self.assertEqual(c1 & c2, set())

        st_since, _, b_since = self._http_request("GET", f"/api/conversation/{large_cid}?sinceByte={d1['nextByte']}")
        self.assertEqual(st_since, 200)
        d_since = json.loads(b_since.decode("utf-8"))
        self.assertEqual(d_since["steps"], [])

        # DB-only conversation returns ok=True, hasTranscript=False, steps=[]
        st_db_only, _, b_db_only = self._http_request("GET", "/api/conversation/44444444-4444-4444-4444-444444444444")
        self.assertEqual(st_db_only, 200)
        d_db_only = json.loads(b_db_only.decode("utf-8"))
        self.assertTrue(d_db_only["ok"])
        self.assertFalse(d_db_only["hasTranscript"])
        self.assertEqual(d_db_only["title"], "DB Only Conversation")
        self.assertEqual(d_db_only["steps"], [])

        # Missing & path traversal return 404 + ok=False
        st_miss, _, b_miss = self._http_request("GET", "/api/conversation/does-not-exist")
        self.assertEqual(st_miss, 404)
        self.assertFalse(json.loads(b_miss.decode("utf-8"))["ok"])

        st_trav, _, b_trav = self._http_request("GET", "/api/conversation/..%2F..%2Fetc%2Fpasswd")
        self.assertEqual(st_trav, 404)
        self.assertFalse(json.loads(b_trav.decode("utf-8"))["ok"])

        # OPTIONS CORS preflight
        st_opt, hdr_opt, _ = self._http_request("OPTIONS", "/api/conversations")
        self.assertEqual(st_opt, 204)
        self.assertEqual(hdr_opt.get("access-control-allow-origin"), "*")

    def test_f4_parse_iso_variable_fractional_digits_and_preinvocation_strip(self) -> None:
        samples = [
            ("2026-11-25 07:12:46.1+00:00", 1795590766100),
            ("2026-11-25 07:12:46.12+00:00", 1795590766120),
            ("2026-11-25 07:12:46.0053+00:00", 1795590766005),
            ("2026-11-27 13:30:32.34503+00:00", 1795786232345),
            ("2026-12-06 10:00:00.123456+00:00", 1796551200123),
            ("2026-12-06 10:00:00.1234567+00:00", 1796551200123),
        ]
        for raw_ts, expected_ms in samples:
            ms, iso = bridge._parse_iso_to_epoch_ms(raw_ts)
            self.assertEqual(ms, expected_ms, f"Mismatch for {raw_ts}: got {ms}")
            self.assertTrue(iso.startswith("2026-"), f"Bad ISO output for {raw_ts}: {iso}")

        self.assertEqual(bridge._parse_iso_to_epoch_ms("0001-01-01 00:00:00+00:00"), (0, ""))

        raw_preinv = "The following system message was injected by a PreInvocation hook:\nActual useful title"
        self.assertEqual(bridge._clean_preview_line(raw_preinv), "")
        self.assertEqual(bridge._extract_system_message_summary(raw_preinv), "Actual useful title")
        inline_preinv = "The following system message was injected by a PreInvocation hook: Inline summary"
        self.assertEqual(bridge._extract_system_message_summary(inline_preinv), "Inline summary")

    def test_f4_backward_pagination_oversized_line_small_limit_and_boundary_validation(self) -> None:
        cid = "88888888-8888-4888-8888-888888888888"
        lines: List[Dict[str, Any]] = [
            {"type": "USER_INPUT", "content": "First_Prompt_Start", "created_at": "2026-12-06T10:00:00Z"},
            {"type": "PLANNER_RESPONSE", "content": "Oversized_" + ("B" * (240 * 1024)), "created_at": "2026-12-06T10:00:01Z"},
        ]
        for idx in range(250):
            lines.append(
                {
                    "type": "USER_INPUT" if idx % 2 == 0 else "PLANNER_RESPONSE",
                    "content": f"Tail_{idx:03d}_" + ("T" * 760),
                    "created_at": f"2026-12-06T10:01:{idx % 60:02d}Z",
                }
            )
        self._write_transcript(cid, lines)

        # 1. Default limitBytes backward pagination must traverse the 240 KB line without stalling
        collected: List[str] = []
        st0, _, b0 = self._http_request("GET", f"/api/conversation/{cid}")
        self.assertEqual(st0, 200)
        d0 = json.loads(b0.decode("utf-8"))
        self.assertTrue(d0["ok"])
        collected.extend(s["content"] for s in d0["steps"])
        cursor = d0["olderEndByte"]
        has_older = d0["hasOlder"]
        hops = 0
        while has_older:
            hops += 1
            self.assertLess(hops, 20, "Pagination exceeded expected hops (possible stall)")
            st_p, _, bp = self._http_request("GET", f"/api/conversation/{cid}?beforeByte={cursor}")
            self.assertEqual(st_p, 200)
            dp = json.loads(bp.decode("utf-8"))
            self.assertTrue(dp["ok"])
            self.assertLess(dp["olderEndByte"], cursor, "olderEndByte must strictly decrease")
            collected.extend(s["content"] for s in dp["steps"])
            cursor = dp["olderEndByte"]
            has_older = dp["hasOlder"]

        self.assertEqual(cursor, 0)
        self.assertFalse(has_older)
        expected_contents = [item["content"] for item in lines]
        self.assertEqual(len(collected), len(expected_contents))
        self.assertEqual(set(collected), set(expected_contents))

        # 2. Normal lines with tiny limitBytes=128 must strictly advance without stalling
        small_cid = "99999999-9999-4999-8999-999999999999"
        small_lines = [
            {"type": "USER_INPUT", "content": f"Small_{i:02d}_" + ("S" * 300), "created_at": f"2026-12-06T11:00:{i:02d}Z"}
            for i in range(6)
        ]
        self._write_transcript(small_cid, small_lines)
        st_s0, _, bs0 = self._http_request("GET", f"/api/conversation/{small_cid}?limitBytes=128")
        self.assertEqual(st_s0, 200)
        ds0 = json.loads(bs0.decode("utf-8"))
        seen_small = [s["content"] for s in ds0["steps"]]
        s_cursor = ds0["olderEndByte"]
        s_older = ds0["hasOlder"]
        s_hops = 0
        while s_older:
            s_hops += 1
            self.assertLess(s_hops, 20, "Small limitBytes pagination stalled")
            st_sp, _, bsp = self._http_request("GET", f"/api/conversation/{small_cid}?beforeByte={s_cursor}&limitBytes=128")
            self.assertEqual(st_sp, 200)
            dsp = json.loads(bsp.decode("utf-8"))
            self.assertLess(dsp["olderEndByte"], s_cursor)
            seen_small.extend(s["content"] for s in dsp["steps"])
            s_cursor = dsp["olderEndByte"]
            s_older = dsp["hasOlder"]
        self.assertEqual(s_cursor, 0)
        self.assertEqual(set(seen_small), {item["content"] for item in small_lines})

        # 3. beforeByte=0 returns 200 with empty steps and olderEndByte=0, hasOlder=False
        st_zero, _, b_zero = self._http_request("GET", f"/api/conversation/{small_cid}?beforeByte=0")
        self.assertEqual(st_zero, 200)
        d_zero = json.loads(b_zero.decode("utf-8"))
        self.assertTrue(d_zero["ok"])
        self.assertEqual(d_zero["steps"], [])
        self.assertEqual(d_zero["olderEndByte"], 0)
        self.assertFalse(d_zero["hasOlder"])

        # 4. Negative beforeByte / sinceByte and limitBytes <= 0 return 400 Bad Request
        for bad_q in ("beforeByte=-1", "sinceByte=-5", "limitBytes=0", "limitBytes=-1"):
            st_bad, _, b_bad = self._http_request("GET", f"/api/conversation/{small_cid}?{bad_q}")
            self.assertEqual(st_bad, 400, f"Expected 400 for {bad_q}, got {st_bad}")
            self.assertFalse(json.loads(b_bad.decode("utf-8"))["ok"])

        # 5. Embedded null byte in conv_id returns 404 cleanly without socket drop
        st_nul, _, b_nul = self._http_request("GET", "/api/conversation/abc%00def")
        self.assertEqual(st_nul, 404)
        self.assertFalse(json.loads(b_nul.decode("utf-8"))["ok"])


class TestBridgeBaseEndpointsAndUdp(BridgeTestCase):
    def test_api_ping_and_head_headers_and_ephemeral_port(self) -> None:
        with mock.patch.object(bridge, "get_local_ipv4_addresses", return_value=["192.168.8.101"]):
            st, hdrs, body = self._http_request("GET", "/api/ping")
            self.assertEqual(st, 200)
            self.assertEqual(hdrs.get("access-control-allow-origin"), "*")
            self.assertEqual(hdrs.get("cache-control"), "no-store")
            data = json.loads(body.decode("utf-8"))
            self.assertTrue(data["ok"])
            self.assertEqual(data["port"], self.port)
            self.assertEqual(data["ips"], ["192.168.8.101"])
            self.assertEqual(set(data["traffic"].keys()), {"activeTunnels", "totalBytes", "speedBps"})

            st_u, _, body_u = self._http_request("GET", "/api/update")
            self.assertEqual(st_u, 200)
            self.assertEqual(json.loads(body_u.decode("utf-8"))["port"], self.port)

            st_h, hdrs_h, body_h = self._http_request("HEAD", "/api/ping")
            self.assertEqual(st_h, 200)
            self.assertGreater(int(hdrs_h.get("content-length", "0")), 0)
            self.assertEqual(body_h, b"")

    def test_api_apk_streaming_and_404_when_missing(self) -> None:
        st_missing, _, body_missing = self._http_request("GET", "/api/apk")
        self.assertEqual(st_missing, 404)
        self.assertFalse(json.loads(body_missing.decode("utf-8"))["ok"])

        apk_dir = self.repo_root / "app" / "build" / "outputs" / "apk" / "debug"
        apk_dir.mkdir(parents=True, exist_ok=True)
        apk_bytes = os.urandom(300 * 1024)
        (apk_dir / "app-debug.apk").write_bytes(apk_bytes)
        (apk_dir / "output-metadata.json").write_text(
            json.dumps({"elements": [{"versionCode": 10, "versionName": "2.0.0"}]}),
            encoding="utf-8",
        )

        st_ok, hdrs, body_apk = self._http_request("GET", "/api/apk")
        self.assertEqual(st_ok, 200)
        self.assertEqual(hdrs.get("content-type"), "application/vnd.android.package-archive")
        self.assertEqual(int(hdrs.get("content-length", "0")), len(apk_bytes))
        self.assertEqual(hashlib.sha256(body_apk).hexdigest(), hashlib.sha256(apk_bytes).hexdigest())

        _, _, ping_body = self._http_request("GET", "/api/ping")
        self.assertEqual(json.loads(ping_body.decode("utf-8"))["latestApk"]["versionCode"], 10)

    def test_udp_discovery_beacon_ephemeral_port(self) -> None:
        stop_ev = threading.Event()
        ready_ev = threading.Event()
        bound_port_holder: List[int] = []

        def on_ready(p: int) -> None:
            bound_port_holder.append(p)
            ready_ev.set()

        t = threading.Thread(
            target=bridge.start_udp_discovery_responder,
            args=(self.port, stop_ev),
            kwargs={"bind_host": "127.0.0.1", "udp_port": 0, "ready_callback": on_ready},
            daemon=True,
        )
        t.start()
        self.addCleanup(stop_ev.set)
        self.assertTrue(ready_ev.wait(timeout=3.0))
        udp_port = bound_port_holder[0]

        with mock.patch.object(bridge, "get_local_ipv4_addresses", return_value=["192.168.8.101"]):
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as cli:
                cli.settimeout(2.0)
                cli.sendto(b"NOISE", ("127.0.0.1", udp_port))
                with self.assertRaises(socket.timeout):
                    cli.recvfrom(1024)

                cli.sendto(b"AGY_DISCOVER", ("127.0.0.1", udp_port))
                raw_reply, _ = cli.recvfrom(4096)
                reply = json.loads(raw_reply.decode("utf-8"))
                self.assertEqual(reply["port"], self.port)
                self.assertEqual(reply["ips"], ["192.168.8.101"])
                self.assertEqual(reply["version"], bridge.BRIDGE_VERSION)
                self.assertIn("latestVersionCode", reply)

        stop_ev.set()
        t.join(timeout=2.0)
        self.assertFalse(t.is_alive())

    def test_oversized_headers_without_terminator_return_400(self) -> None:
        with socket.create_connection(("127.0.0.1", self.port), timeout=3.0) as sock:
            sock.sendall(b"GET /api/ping HTTP/1.1\r\nX-Pad: " + (b"A" * 33000))
            resp = b""
            while True:
                chunk = sock.recv(4096)
                if not chunk:
                    break
                resp += chunk
        self.assertTrue(resp.startswith(b"HTTP/1.1 400 Bad Request"))


class TestBridgeTier5Hardening(BridgeTestCase):
    def _write_raw_transcript(self, cid: str, raw_lines: List[bytes]) -> Path:
        tr_dir = self.brain_dir / cid / ".system_generated" / "logs"
        tr_dir.mkdir(parents=True, exist_ok=True)
        tr_path = tr_dir / "transcript.jsonl"
        tr_path.write_bytes(b"\n".join(raw_lines) + b"\n")
        return tr_path

    def test_t5_sqlite_integer_and_null_last_modified_time_do_not_crash(self) -> None:
        _create_sample_summaries_db(self.db_path, wal_mode=False)
        conn = sqlite3.connect(str(self.db_path))
        conn.execute(
            "INSERT INTO conversation_summaries (conversation_id, title, preview, step_count, last_modified_time, agent_name, parent_conversation_id) "
            "VALUES (?, ?, ?, ?, ?, ?, ?)",
            ("conv-int-sec", "Int Seconds", "Preview int", 2, 1733500000, "agent", ""),
        )
        conn.execute(
            "INSERT INTO conversation_summaries (conversation_id, title, preview, step_count, last_modified_time, agent_name, parent_conversation_id) "
            "VALUES (?, ?, ?, ?, ?, ?, ?)",
            ("conv-null-ts", "Null TS", "Preview null", 1, "not-an-iso", "agent", ""),
        )
        conn.commit()
        conn.close()

        # Also verify _parse_iso_to_epoch_ms handles raw int, float, and None directly
        ms_int, iso_int = bridge._parse_iso_to_epoch_ms(1733500000)
        self.assertGreater(ms_int, 0)
        self.assertTrue(iso_int.startswith("2024-"))
        self.assertEqual(bridge._parse_iso_to_epoch_ms(None), (0, ""))

        st, _, body = self._http_request("GET", "/api/conversations")
        self.assertEqual(st, 200)
        data = json.loads(body.decode("utf-8"))
        self.assertTrue(data["ok"])
        items = {it["id"]: it for it in data["items"]}
        self.assertIn("conv-int-sec", items)
        self.assertIn("conv-null-ts", items)
        self.assertTrue(items["conv-int-sec"]["lastModifiedTime"].startswith("2024-"))

    def test_t5_conversation_dot_traversal_rejected_404(self) -> None:
        self._write_raw_transcript(".", [b'{"type":"USER_INPUT","content":"leak"}'])
        for bad_path in ("/api/conversation/.", "/api/conversation/%2e", "/api/conversation/.."):
            st, _, body = self._http_request("GET", bad_path)
            self.assertEqual(st, 404, f"Expected 404 for {bad_path}, got {st}")
            self.assertFalse(json.loads(body.decode("utf-8"))["ok"])

    def test_t5_limit_bytes_expands_past_trailing_system_messages(self) -> None:
        cid = "aaaaaaaa-1111-4111-8111-111111111111"
        lines: List[bytes] = [
            json.dumps({"type": "USER_INPUT", "content": "Early user question"}).encode("utf-8"),
            json.dumps({"type": "PLANNER_RESPONSE", "content": "Early planner answer"}).encode("utf-8"),
        ]
        # Append ~170 KB of trailing SYSTEM_MESSAGE lines so 131072-byte tail has zero dialog steps
        pad = "X" * 900
        for i in range(180):
            lines.append(
                json.dumps({"type": "SYSTEM_MESSAGE", "content": f"sys-{i}-{pad}"}).encode("utf-8")
            )
        self._write_raw_transcript(cid, lines)

        st, _, body = self._http_request("GET", f"/api/conversation/{cid}?limitBytes=131072")
        self.assertEqual(st, 200)
        data = json.loads(body.decode("utf-8"))
        self.assertTrue(data["ok"])
        contents = [s["content"] for s in data["steps"]]
        self.assertIn("Early user question", contents)
        self.assertIn("Early planner answer", contents)

    def test_t5_proxy_does_not_hijack_other_local_port_api_endpoints(self) -> None:
        class _OtherServerHandler(socketserver.BaseRequestHandler):
            def handle(self) -> None:
                buf = b""
                while b"\r\n\r\n" not in buf:
                    c = self.request.recv(4096)
                    if not c:
                        break
                    buf += c
                payload = json.dumps({"ok": True, "service": "other-local-service"}).encode("utf-8")
                self.request.sendall(
                    (
                        "HTTP/1.1 200 OK\r\n"
                        "Content-Type: application/json\r\n"
                        f"Content-Length: {len(payload)}\r\n"
                        "Connection: close\r\n\r\n"
                    ).encode("latin-1")
                    + payload
                )

        other_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _OtherServerHandler)
        other_port = _start_server(other_srv)
        self.addCleanup(_stop_server, other_srv)

        # Request aimed at other_port sent via bridge HTTP proxy MUST forward to other_port
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5.0)
        try:
            conn.request("GET", f"http://127.0.0.1:{other_port}/api/ping")
            resp = conn.getresponse()
            data = json.loads(resp.read().decode("utf-8"))
            self.assertEqual(resp.status, 200)
            self.assertEqual(data.get("service"), "other-local-service")
        finally:
            conn.close()

        # Request aimed at bridge's own port MUST still be handled locally
        conn2 = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5.0)
        try:
            conn2.request("GET", f"http://127.0.0.1:{self.port}/api/ping")
            resp2 = conn2.getresponse()
            data2 = json.loads(resp2.read().decode("utf-8"))
            self.assertEqual(resp2.status, 200)
            self.assertEqual(data2.get("service"), "antigravity-local-bridge")
        finally:
            conn2.close()

    def test_t5_out_of_range_ports_rejected_immediately(self) -> None:
        for bad_target in ("127.0.0.1:99999", "127.0.0.1:0"):
            t0 = time.monotonic()
            with socket.create_connection(("127.0.0.1", self.port), timeout=2.0) as sock:
                sock.settimeout(2.0)
                sock.sendall(f"CONNECT {bad_target} HTTP/1.1\r\nHost: {bad_target}\r\n\r\n".encode("latin-1"))
                resp = sock.recv(4096)
            elapsed = time.monotonic() - t0
            self.assertLess(elapsed, 0.5, f"Out-of-range port {bad_target} stalled for {elapsed:.2f}s")
            self.assertTrue(
                resp.startswith(b"HTTP/1.1 400 ") or resp.startswith(b"HTTP/1.1 502 "),
                f"Unexpected response for {bad_target}: {resp!r}",
            )

    def test_t5_windows_registry_proxy_server_strips_scheme(self) -> None:
        echo_srv = _ThreadingTestTCPServer(("127.0.0.1", 0), _MockEchoHandler)
        proxy_port = _start_server(echo_srv)
        self.addCleanup(_stop_server, echo_srv)

        fake_winreg = mock.MagicMock()
        fake_winreg.HKEY_CURRENT_USER = object()
        fake_key = mock.MagicMock()
        fake_winreg.OpenKey.return_value.__enter__.return_value = fake_key
        fake_winreg.QueryValueEx.side_effect = lambda _k, name: (
            (1, 4) if name == "ProxyEnable" else (f"http://127.0.0.1:{proxy_port}/", 1)
        )

        # Stop the setUp mock patcher for detect_pc_upstream_proxy and call real function
        self.patchers[3].stop()
        try:
            bridge.reset_runtime_caches_for_test()
            with mock.patch.dict(os.environ, {"AGY_UPSTREAM_PROXY": ""}, clear=False), \
                 mock.patch.object(bridge.os, "name", "nt"), \
                 mock.patch.dict(sys.modules, {"winreg": fake_winreg}):
                detected = bridge.detect_pc_upstream_proxy()
                self.assertEqual(detected, ("127.0.0.1", proxy_port))
        finally:
            self.patchers[3].start()

    def test_t5_concurrent_wal_writer_limit_offset_clamping_and_fts_presence(self) -> None:
        _create_sample_summaries_db(self.db_path, wal_mode=True)
        conn = sqlite3.connect(str(self.db_path))
        conn.execute("PRAGMA journal_mode = WAL")
        conn.execute(
            "CREATE VIRTUAL TABLE conversations_fts USING fts5(conversation_id, title, preview)"
        )
        for i in range(5):
            cid = f"wal-conv-{i}"
            conn.execute(
                "INSERT INTO conversation_summaries (conversation_id, title, preview, step_count, last_modified_time) "
                "VALUES (?, ?, ?, ?, ?)",
                (cid, f"Title {i}", f"AlphaKeyword {i}", i + 1, f"2026-12-06T12:0{i}:00Z"),
            )
            conn.execute(
                "INSERT INTO conversations_fts (conversation_id, title, preview) VALUES (?, ?, ?)",
                (cid, f"Title {i}", f"AlphaKeyword {i}"),
            )
        conn.commit()

        # Negative limit/offset clamped safely
        st_neg, _, b_neg = self._http_request("GET", "/api/conversations?limit=-1&offset=-5")
        self.assertEqual(st_neg, 200)
        d_neg = json.loads(b_neg.decode("utf-8"))
        self.assertTrue(d_neg["ok"])
        self.assertEqual(len(d_neg["items"]), 1)

        # FTS search matches
        st_fts, _, b_fts = self._http_request("GET", "/api/conversations?q=AlphaKeyword")
        self.assertEqual(st_fts, 200)
        self.assertEqual(json.loads(b_fts.decode("utf-8"))["totalConversations"], 5)

        # Concurrent WAL writer while reading list_conversations_fast
        stop_writer = threading.Event()
        writer_errors: List[Exception] = []

        def wal_writer() -> None:
            try:
                wconn = sqlite3.connect(str(self.db_path), timeout=5.0)
                idx = 10
                while not stop_writer.is_set():
                    wconn.execute(
                        "INSERT OR REPLACE INTO conversation_summaries "
                        "(conversation_id, title, preview, step_count, last_modified_time) VALUES (?, ?, ?, ?, ?)",
                        (f"wal-live-{idx % 3}", f"Live {idx}", "live", 1, "2026-12-06T13:00:00Z"),
                    )
                    wconn.commit()
                    idx += 1
                    time.sleep(0.01)
                wconn.close()
            except Exception as exc:
                writer_errors.append(exc)

        wt = threading.Thread(target=wal_writer, daemon=True)
        wt.start()
        try:
            for _ in range(10):
                st_r, _, b_r = self._http_request("GET", "/api/conversations")
                self.assertEqual(st_r, 200)
                self.assertTrue(json.loads(b_r.decode("utf-8"))["ok"])
        finally:
            stop_writer.set()
            wt.join(timeout=2.0)
            conn.close()
        self.assertEqual(writer_errors, [])

        # Without FTS table, fallback search still works cleanly
        no_fts_db = self.tmp_path / "no_fts.db"
        _create_sample_summaries_db(no_fts_db, wal_mode=False)
        c2 = sqlite3.connect(str(no_fts_db))
        c2.execute(
            "INSERT INTO conversation_summaries (conversation_id, title, preview, step_count, last_modified_time) "
            "VALUES (?, ?, ?, ?, ?)",
            ("no-fts-1", "Fallback Search Target", "Body", 1, "2026-12-06T14:00:00Z"),
        )
        c2.commit()
        c2.close()
        with mock.patch.object(bridge, "_get_summaries_db_path", return_value=no_fts_db):
            res_no_fts = bridge.list_conversations_fast(query="Fallback")
            self.assertTrue(res_no_fts["ok"])
            self.assertEqual(res_no_fts["totalConversations"], 1)

    def test_t5_apk_metadata_does_not_cache_zero_version_when_metadata_written_later(self) -> None:
        apk_dir = self.tmp_path / "repo" / "app" / "build" / "outputs" / "apk" / "debug"
        apk_dir.mkdir(parents=True, exist_ok=True)
        apk_file = apk_dir / "app-debug.apk"
        meta_file = apk_dir / "output-metadata.json"
        apk_file.write_bytes(b"PK\x03\x04dummy-apk")

        with mock.patch.dict(os.environ, {"AGY_REPO_ROOT": str(self.tmp_path / "repo")}):
            bridge.reset_runtime_caches_for_test()
            m1 = bridge.get_local_apk_metadata()
            self.assertEqual(m1["versionCode"], 0)

            # Simulate Gradle writing output-metadata.json right after app-debug.apk
            meta_file.write_text(
                json.dumps({"elements": [{"versionCode": 21, "versionName": "2.1.0"}]}),
                encoding="utf-8",
            )
            m2 = bridge.get_local_apk_metadata()
            self.assertEqual(m2["versionCode"], 21)
            self.assertEqual(m2["versionName"], "2.1.0")

    def test_t5_conversation_new_endpoint_and_insiders_discovery(self) -> None:
        # 1. Start a mock language_server HTTP endpoint for StartCascade
        received: Dict[str, Any] = {}

        class _MockLSHandler(socketserver.BaseRequestHandler):
            def handle(self) -> None:
                raw = self.request.recv(4096).decode("utf-8", errors="replace")
                received["raw"] = raw
                body = json.dumps({"cascadeId": "mock-cascade-uuid-1234"}).encode("utf-8")
                resp = (
                    f"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                    f"Content-Length: {len(body)}\r\nConnection: close\r\n\r\n"
                ).encode("latin-1") + body
                self.request.sendall(resp)

        ls_srv = bridge.ThreadedTCPServer(("127.0.0.1", 0), _MockLSHandler)
        ls_port = ls_srv.server_address[1]
        ls_thread = threading.Thread(target=ls_srv.serve_forever, daemon=True)
        ls_thread.start()
        try:
            fake_home = self.tmp_path / "fake_home"
            insiders_daemon = fake_home / ".gemini" / "antigravity-insiders" / "daemon"
            insiders_daemon.mkdir(parents=True, exist_ok=True)
            (insiders_daemon / "hub_mock.json").write_text(
                json.dumps({"httpPort": ls_port, "csrfToken": "tok-insiders-99"}),
                encoding="utf-8",
            )
            with mock.patch("pathlib.Path.home", return_value=fake_home):
                discovered = bridge.TunnelTCPHandler._discover_active_language_server()
                self.assertEqual(discovered, (ls_port, "tok-insiders-99"))

                status, _, body = self._http_request("POST", "/api/conversation/new")
                self.assertEqual(status, 200)
                parsed = json.loads(body.decode("utf-8"))
                self.assertTrue(parsed["ok"])
                self.assertEqual(parsed["cascadeId"], "mock-cascade-uuid-1234")
                self.assertIn("tok-insiders-99", received.get("raw", ""))

            # 2. When no language_server is discoverable, returns 503 cleanly
            empty_home = self.tmp_path / "empty_home"
            empty_home.mkdir(parents=True, exist_ok=True)
            with mock.patch("pathlib.Path.home", return_value=empty_home):
                st_503, _, body_503 = self._http_request("POST", "/api/conversation/new")
                self.assertEqual(st_503, 503)
                self.assertEqual(json.loads(body_503.decode("utf-8"))["error"], "language_server_unavailable")
        finally:
            ls_srv.shutdown()
            ls_srv.server_close()


if __name__ == "__main__":
    unittest.main()
