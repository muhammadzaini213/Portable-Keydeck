#!/usr/bin/env python3
"""CI smoke test for the bundled KeyDeck server binary.

Starts it the way the desktop receiver does (stdin pipe +
--exit-on-stdin-close), checks that /status answers, closes the pipe and
checks that the server really stops and frees the port. This also covers the
PyInstaller one-file launcher, whose inner Python process must exit too.

Usage: python scripts/ci-smoke-server.py path/to/keydeck-server
"""
import subprocess
import sys
import time
import urllib.request

PORT = 18090


def status_ok():
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/status", timeout=1) as resp:
            return resp.status == 200
    except Exception:
        return False


def wait_for(condition, seconds):
    deadline = time.time() + seconds
    while time.time() < deadline:
        if condition():
            return True
        time.sleep(0.3)
    return condition()


def main():
    binary = sys.argv[1]
    subprocess.run([binary, "--help"], check=True, stdout=subprocess.DEVNULL)

    proc = subprocess.Popen(
        [binary, "--dry-run", "--no-bluetooth", "--no-qr", "--port", str(PORT),
         "--exit-on-stdin-close"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
    )
    try:
        if not wait_for(status_ok, 30):
            sys.exit("FAIL: server did not answer /status")
        print("ok: /status answers")

        proc.stdin.close()
        if not wait_for(lambda: not status_ok(), 15):
            sys.exit("FAIL: server still answers after its stdin pipe closed")
        try:
            proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            sys.exit("FAIL: server process did not exit after its stdin pipe closed")
        print("ok: server stopped after the pipe closed")
    finally:
        if proc.poll() is None:
            proc.kill()
        output = proc.stdout.read().decode(errors="replace") if proc.stdout else ""
        print("--- server output ---")
        print(output)


if __name__ == "__main__":
    main()
