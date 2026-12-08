#!/usr/bin/env python3
"""LOCAL TESTING ONLY. Lets the backend (which speaks Vertex) use a Gemini Developer API key.

Run it, then start the backend with GEMINI_BASE_URL=http://localhost:9100.
Key and model names come from ENV_FILE (default: the AI service's .env). The key is never printed or logged.
SHIM_MODEL forces one model (no fallback); otherwise PRIMARY_MODEL, then FALLBACK_MODEL on a 429.
SHIM_MIN_INTERVAL spaces calls (seconds); the free tier allows only a few requests per minute (13 is safe for 5/min).
"""
import json, os, threading, time, urllib.error, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
ENV_FILE = os.environ.get("ENV_FILE", os.path.join(HERE, "../../../AI_Extraction_Marking_service/.env"))
cfg = dict(l.strip().split("=", 1) for l in open(ENV_FILE) if "=" in l and not l.startswith("#"))
KEY = cfg["GEMINI_API_KEY"]
FORCED = os.environ.get("SHIM_MODEL")
MODELS = [FORCED] if FORCED else [m for m in (cfg.get("PRIMARY_MODEL"), cfg.get("FALLBACK_MODEL")) if m]
STATS = {"models": MODELS, "ok": 0, "errors": {}, "prompt_tokens": 0, "output_tokens": 0}

MIN_INTERVAL = float(os.environ.get("SHIM_MIN_INTERVAL", "0"))
_pace_lock, _last = threading.Lock(), [0.0]


def pace():
    with _pace_lock:
        time.sleep(max(0.0, _last[0] + MIN_INTERVAL - time.monotonic()))
        _last[0] = time.monotonic()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _send(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read_body(self):
        if "chunked" not in self.headers.get("Transfer-Encoding", "").lower():
            return self.rfile.read(int(self.headers.get("Content-Length", 0)))
        body = b""
        while True:
            size = int(self.rfile.readline().strip().split(b";")[0] or b"0", 16)
            if size == 0:
                self.rfile.readline()
                return body
            body += self.rfile.read(size)
            self.rfile.readline()

    def do_GET(self):
        self._send(200, STATS)

    def do_POST(self):
        body = self._read_body()
        if not self.path.endswith(":generateContent"):
            return self._send(404, {"error": "unsupported"})
        code, data = 500, {"error": "no model configured"}
        for model in MODELS:
            pace()
            req = urllib.request.Request(
                f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent",
                data=body, headers={"x-goog-api-key": KEY, "Content-Type": "application/json"})
            try:
                with urllib.request.urlopen(req, timeout=170) as r:
                    code, data = r.status, json.loads(r.read())
            except urllib.error.HTTPError as e:
                code = e.code
                try:
                    data = json.loads(e.read())
                except ValueError:
                    data = {"error": str(e)}
            except OSError as e:
                code, data = 504, {"error": str(e)}
            if code != 429:
                break
        if code == 200:
            for cand in data.get("candidates", []):
                parts = [p for p in cand.get("content", {}).get("parts", []) if not p.get("thought")]
                cand["content"]["parts"] = [{"text": "".join(p.get("text", "") for p in parts)}]
            usage = data.get("usageMetadata", {})
            STATS["ok"] += 1
            STATS["prompt_tokens"] += usage.get("promptTokenCount", 0)
            STATS["output_tokens"] += usage.get("candidatesTokenCount", 0)
        else:
            STATS["errors"][str(code)] = STATS["errors"].get(str(code), 0) + 1
        self._send(code, data)


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", 9100), Handler).serve_forever()
