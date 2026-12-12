"""Fake pager: stores every Alertmanager webhook so game days can check who got paged, and when.

POST /<receiver>     Alertmanager webhook (receiver is "page", "ticket" or "watchdog")
GET  /notifications  everything received so far, as JSON
"""
import json
import threading
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LOCK = threading.Lock()
NOTIFICATIONS = []


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        payload = json.loads(self.rfile.read(length) or b"{}")
        entry = {
            "received_at": datetime.now(timezone.utc).isoformat(),
            "receiver": self.path.strip("/"),
            "status": payload.get("status"),
            "alerts": [
                {"alertname": a["labels"].get("alertname"), "status": a.get("status"),
                 "severity": a["labels"].get("severity"), "startsAt": a.get("startsAt"),
                 "endsAt": a.get("endsAt")}
                for a in payload.get("alerts", [])
            ],
        }
        with LOCK:
            NOTIFICATIONS.append(entry)
        print(json.dumps(entry), flush=True)
        self.send_response(200)
        self.end_headers()

    def do_GET(self):
        if not self.path.startswith("/notifications"):
            self.send_response(404)
            self.end_headers()
            return
        with LOCK:
            body = json.dumps(NOTIFICATIONS).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


ThreadingHTTPServer(("", 8000), Handler).serve_forever()
