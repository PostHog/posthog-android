"""Accepts every PostHog request and appends each captured event to a JSON-lines file."""

import gzip
import json
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer

OUT = sys.argv[2]


def events(payload):
    if isinstance(payload, dict):
        if "event" in payload:
            yield payload
        for value in payload.values():
            if isinstance(value, (dict, list)):
                yield from events(value)
    elif isinstance(payload, list):
        for item in payload:
            yield from events(item)


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if body[:2] == b"\x1f\x8b":
            body = gzip.decompress(body)
        try:
            with open(OUT, "a") as out:
                for event in events(json.loads(body)):
                    out.write(json.dumps(event) + "\n")
        except ValueError:
            pass
        self.reply()

    def do_GET(self):
        self.reply()

    def reply(self):
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(b'{"flags": {}}')

    def log_message(self, *args):
        pass


HTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
