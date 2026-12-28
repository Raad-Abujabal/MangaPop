"""Serve the same fixture over localhost. Only print page numbers and device epochs."""
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import re

PAGE = Path(__file__).with_name("fixture.html").read_bytes()


class Fixture(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        shown = re.fullmatch(r"/shown/([0-9]{1,2})/([0-9]{13})", self.path)
        if shown:
            print(*shown.groups(), sep=",", flush=True)
            self.send_response(204)
            self.end_headers()
        elif self.path.split("?")[0] == "/mp":
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(PAGE)))
            self.end_headers()
            self.wfile.write(PAGE)
        else:
            self.send_error(404)


if __name__ == "__main__":
    HTTPServer(("127.0.0.1", 17938), Fixture).serve_forever()
