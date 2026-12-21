#!/usr/bin/env python3
"""Protocol parity test: old Python server vs the Rust server.

Replays messages.jsonl over WebSocket against both servers and compares
  * the uinput events each one produces (the Python server runs with its
    Linux uinput code writing to a log instead of /dev/uinput; the Rust
    server runs with --event-log), and
  * the /status JSON, minus the Bluetooth fields the Rust server dropped.
The Rust server requires its per-start pairing token on /ws; the old Python
server has no auth, so the token is read from the Rust /pair page and only
added to the Rust WebSocket URL.

The Python server is no longer in the tree; CI takes it from git history:

  git show 8f22e0b:server.py > /tmp/server.py
  python3 tests/protocol/parity.py --python-server /tmp/server.py \
      --rust-server tauri/src-tauri/target/debug/keydeck-server

With --write-expected the Python events are saved as expected-events.txt
(the golden file the Rust integration test compares against).

Linux only (the Python uinput logic imports fcntl). Standard library only.
"""
import argparse
import base64
import json
import os
import re
import socket
import subprocess
import sys
import tempfile
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))

# Runs the old server.py with its uinput writes going to a log file.
RECORDER = r'''
import importlib.util, sys
path, log_path = sys.argv[1], sys.argv[2]
sys.argv = [path] + sys.argv[3:]
spec = importlib.util.spec_from_file_location("old_server", path)
srv = importlib.util.module_from_spec(spec)
spec.loader.exec_module(srv)
NAMES = {101: "keyboard", 102: "mouse", 103: "touch", 104: "gamepad"}
log = open(log_path, "w", buffering=1)

class RecordingInput(srv.DeckInput):
    def __init__(self, dry_run=False):
        super().__init__(dry_run=True)
        self.dry_run = False
        self.kb_fd, self.mouse_fd, self.touch_fd, self.gamepad_fd = 101, 102, 103, 104

    @staticmethod
    def _pack(fd, events):
        for ev_type, code, value in list(events) + [(srv.EV_SYN, srv.SYN_REPORT, 0)]:
            log.write(f"{NAMES[fd]} {int(ev_type)} {int(code)} {int(value)}\n")

    def close(self):
        pass

srv.DeckInput = RecordingInput
srv.main()
'''


def free_port():
    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    return port


def http_get(port, path):
    with urllib.request.urlopen(f"http://127.0.0.1:{port}{path}", timeout=2) as resp:
        return resp.read().decode()


def wait_status(port, proc, seconds=30):
    deadline = time.time() + seconds
    while time.time() < deadline:
        if proc.poll() is not None:
            sys.exit(f"FAIL: server exited early:\n{proc.stdout.read().decode(errors='replace')}")
        try:
            return http_get(port, "/status")
        except Exception:
            time.sleep(0.2)
    sys.exit("FAIL: server did not answer /status")


class WsClient:
    def __init__(self, port, token=None):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=5)
        key = base64.b64encode(os.urandom(16)).decode()
        path = f"/ws?t={token}" if token else "/ws"
        self.sock.sendall(
            f"GET {path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nUpgrade: websocket\r\n"
            f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n\r\n".encode())
        head = b""
        while b"\r\n\r\n" not in head:
            chunk = self.sock.recv(1024)
            if not chunk:
                sys.exit("FAIL: no WebSocket handshake")
            head += chunk
        if not head.startswith(b"HTTP/1.1 101"):
            sys.exit(f"FAIL: bad handshake: {head!r}")

    def send(self, text, opcode=0x1):
        payload = text.encode()
        mask = os.urandom(4)
        header = bytearray([0x80 | opcode])
        if len(payload) < 126:
            header.append(0x80 | len(payload))
        else:
            header.append(0x80 | 126)
            header += len(payload).to_bytes(2, "big")
        body = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.sock.sendall(bytes(header) + mask + body)

    def close(self):
        try:
            self.send("", opcode=0x8)
            self.sock.settimeout(2)
            while self.sock.recv(1024):
                pass
        except OSError:
            pass
        self.sock.close()


def wait_stable(path, quiet=0.5, seconds=10):
    deadline = time.time() + seconds
    last = None
    since = time.time()
    while time.time() < deadline:
        size = os.path.getsize(path) if os.path.exists(path) else -1
        if size != last:
            last, since = size, time.time()
        elif time.time() - since >= quiet:
            return
        time.sleep(0.05)


def pairing_token(port):
    """The Rust server puts its per-start token in the loopback pairing page."""
    page = http_get(port, "/pair")
    match = re.search(r"\?t=([0-9a-f]{32})", page)
    if not match:
        sys.exit(f"FAIL: no pairing token in /pair: {page[:200]!r}")
    return match.group(1)

def replay(port, log_path, token=None):
    with open(os.path.join(HERE, "messages.jsonl"), encoding="utf-8") as f:
        lines = [line.rstrip("\n") for line in f if line.strip()]
    client = WsClient(port, token)
    for line in lines:
        if line == "#reconnect":
            client.close()
            wait_stable(log_path)
            client = WsClient(port, token)
            continue
        client.send(line)
    # Ping must be answered and must not change anything.
    client.send("hi", opcode=0x9)
    client.close()
    wait_stable(log_path)
    with open(log_path, encoding="utf-8") as f:
        return f.read()


def normalize_status(text, port):
    status = json.loads(text)
    status.pop("bluetooth_name", None)
    status.pop("bluetooth_channel", None)
    # Python's json.dumps formatting, the same one the Rust server writes.
    return json.dumps(status).replace(str(port), "<port>")


def run_server(cmd, log_path, port, token_required=False):
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT)
    try:
        status = wait_status(port, proc)
        token = pairing_token(port) if token_required else None
        events = replay(port, log_path, token)
    finally:
        try:
            proc.stdin.close()
            proc.wait(timeout=15)
        except Exception:
            proc.kill()
    return status, events, proc.stdout.read().decode(errors="replace")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--python-server", required=True)
    parser.add_argument("--rust-server", required=True)
    parser.add_argument("--write-expected", action="store_true")
    args = parser.parse_args()

    tmp = tempfile.mkdtemp(prefix="keydeck-parity-")
    py_log = os.path.join(tmp, "python-events.txt")
    rs_log = os.path.join(tmp, "rust-events.txt")
    recorder = os.path.join(tmp, "recorder.py")
    with open(recorder, "w") as f:
        f.write(RECORDER)

    py_port = free_port()
    py_status, py_events, py_out = run_server(
        [sys.executable, recorder, args.python_server, py_log,
         "--dry-run", "--no-bluetooth", "--no-qr", "--port", str(py_port),
         "--exit-on-stdin-close"], py_log, py_port)
    rs_port = free_port()
    rs_status, rs_events, rs_out = run_server(
        [args.rust_server, "--dry-run", "--no-qr", "--port", str(rs_port),
         "--event-log", rs_log, "--exit-on-stdin-close"], rs_log, rs_port,
        token_required=True)

    failed = False
    py_norm = normalize_status(py_status, py_port)
    rs_raw = rs_status.replace(str(rs_port), "<port>")
    if py_norm != rs_raw:
        failed = True
        print("FAIL: /status differs\n  python:", py_norm, "\n  rust:  ", rs_raw)
    else:
        print("ok: /status matches:", rs_raw)

    if py_events != rs_events:
        failed = True
        print("FAIL: input events differ")
        py_lines, rs_lines = py_events.splitlines(), rs_events.splitlines()
        for i in range(max(len(py_lines), len(rs_lines))):
            a = py_lines[i] if i < len(py_lines) else "<none>"
            b = rs_lines[i] if i < len(rs_lines) else "<none>"
            if a != b:
                print(f"  line {i + 1}: python {a!r} rust {b!r}")
                break
    else:
        print(f"ok: {len(rs_events.splitlines())} input events match")

    bye = "[deck] virtual devices removed. Bye."
    if bye not in rs_out:
        failed = True
        print("FAIL: Rust server did not shut down cleanly after stdin closed")
    else:
        print("ok: Rust server stopped after its stdin pipe closed")

    if args.write_expected:
        with open(os.path.join(HERE, "expected-events.txt"), "w") as f:
            f.write(py_events)
        print("wrote expected-events.txt")
    if failed:
        print("--- python server output ---\n" + py_out)
        print("--- rust server output ---\n" + rs_out)
        sys.exit(1)


if __name__ == "__main__":
    main()
