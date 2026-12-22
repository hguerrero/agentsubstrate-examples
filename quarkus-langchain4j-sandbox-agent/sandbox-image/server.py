#!/usr/bin/env python3
"""A small, stateful code-execution server that runs inside an Agent Substrate actor.

The agent never runs generated code itself. It sends the code here, over HTTP, through
the Substrate router, and this process runs it inside the actor's sandbox.

Endpoints
  GET  /healthz   liveness. The ActorTemplate's wakeupProbe polls it.
  GET  /status    pid, boot time and run counters. Use it to see that a resumed actor is
                  the same process as before the suspend (a MEMORY snapshot).
  POST /exec      {"language": "python" | "shell", "code": "...", "timeoutSeconds": 30}

Python code runs in one long-lived namespace, like a notebook kernel, so variables and
imports survive between calls. With a MEMORY snapshot they also survive suspend and
resume. Shell commands run as fresh subprocesses in /workspace. Files under /workspace
persist the same way.

Only the standard library is used for serving, so the image stays small.
"""
import contextlib
import io
import json
import os
import signal
import subprocess
import sys
import time
import traceback
from http.server import BaseHTTPRequestHandler, HTTPServer

PORT = int(os.environ.get("PORT", "8080"))
WORKSPACE = os.environ.get("WORKSPACE", "/workspace")
MAX_OUTPUT_BYTES = int(os.environ.get("MAX_OUTPUT_BYTES", str(64 * 1024)))
DEFAULT_TIMEOUT = 30
MAX_TIMEOUT = 300

BOOT_TIME = time.time()
STATE = {"python_runs": 0, "shell_runs": 0}
NAMESPACE = {"__name__": "__sandbox__"}  # shared by every python run


class Timeout(Exception):
    pass


def _on_alarm(signum, frame):
    raise Timeout()


def _clip(text):
    data = text.encode("utf-8", "replace")
    if len(data) <= MAX_OUTPUT_BYTES:
        return text
    kept = data[:MAX_OUTPUT_BYTES].decode("utf-8", "ignore")
    return kept + f"\n... [output truncated at {MAX_OUTPUT_BYTES} bytes]"


def run_python(code, timeout):
    out, err = io.StringIO(), io.StringIO()
    exit_code = 0
    signal.signal(signal.SIGALRM, _on_alarm)
    signal.setitimer(signal.ITIMER_REAL, timeout)
    try:
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            exec(compile(code, "<sandbox>", "exec"), NAMESPACE)
    except Timeout:
        err.write(f"TimeoutError: code did not finish within {timeout}s\n")
        exit_code = 124
    except SystemExit as e:
        exit_code = e.code if isinstance(e.code, int) else (0 if e.code is None else 1)
    except BaseException as e:
        # Skip this server's own exec() frame so the agent sees only its code's traceback.
        text = "".join(traceback.format_exception(type(e), e, e.__traceback__.tb_next))
        err.write(text.replace('File "<sandbox>"', 'File "<code>"'))
        exit_code = 1
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
    return out.getvalue(), err.getvalue(), exit_code


def run_shell(command, timeout):
    try:
        proc = subprocess.run(
            ["sh", "-c", command],
            cwd=WORKSPACE,
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        return proc.stdout, proc.stderr, proc.returncode
    except subprocess.TimeoutExpired as e:
        out = e.stdout.decode() if isinstance(e.stdout, bytes) else (e.stdout or "")
        err = e.stderr.decode() if isinstance(e.stderr, bytes) else (e.stderr or "")
        return out, err + f"TimeoutError: command did not finish within {timeout}s\n", 124


class Handler(BaseHTTPRequestHandler):
    # One request per connection. The server is single-threaded (SIGALRM timeouts need the
    # main thread), so a kept-alive connection would block every other connection until the
    # router's proxy gave it up. Closing after each response avoids that.
    protocol_version = "HTTP/1.0"
    timeout = 60  # a client that connects and goes quiet cannot wedge the server

    def _send(self, status, payload):
        body = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/healthz":
            self._send(200, {"ok": True})
        elif self.path == "/status":
            self._send(200, {
                "pid": os.getpid(),
                "bootTime": BOOT_TIME,
                "uptimeSeconds": round(time.time() - BOOT_TIME, 1),
                "pythonRuns": STATE["python_runs"],
                "shellRuns": STATE["shell_runs"],
                "variables": sorted(k for k in NAMESPACE if not k.startswith("__")),
            })
        else:
            self._send(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/exec":
            self._send(404, {"error": "not found"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            req = json.loads(self.rfile.read(length) or b"{}")
            language = req.get("language", "python")
            code = req["code"]
            timeout = max(1, min(int(req.get("timeoutSeconds", DEFAULT_TIMEOUT)), MAX_TIMEOUT))
            if language not in ("python", "shell"):
                raise ValueError("language must be 'python' or 'shell'")
            if not isinstance(code, str):
                raise ValueError("code must be a string")
        except (KeyError, ValueError, TypeError) as e:
            self._send(400, {"error": f"bad request: {e}"})
            return

        started = time.time()
        if language == "python":
            STATE["python_runs"] += 1
            stdout, stderr, exit_code = run_python(code, timeout)
        else:
            STATE["shell_runs"] += 1
            stdout, stderr, exit_code = run_shell(code, timeout)
        self._send(200, {
            "stdout": _clip(stdout),
            "stderr": _clip(stderr),
            "exitCode": exit_code,
            "durationMs": int((time.time() - started) * 1000),
        })

    def log_message(self, fmt, *args):
        sys.stderr.write("%s - %s\n" % (self.address_string(), fmt % args))


def main():
    os.makedirs(WORKSPACE, exist_ok=True)
    os.chdir(WORKSPACE)
    server = HTTPServer(("0.0.0.0", PORT), Handler)  # single-threaded on purpose: SIGALRM needs the main thread
    print(f"sandbox server listening on :{PORT}, workspace {WORKSPACE}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
