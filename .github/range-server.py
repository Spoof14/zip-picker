"""Serves a folder with support for byte ranges, for tests. Usage: range-server.py FOLDER PORT"""
import http.server
import pathlib
import re
import sys


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        data = (pathlib.Path(sys.argv[1]) / pathlib.Path(self.path).name).read_bytes()
        m = re.match(r"bytes=(\d+)-(\d+)", self.headers.get("Range", ""))
        self.send_response(206 if m else 200)
        if m:
            start, end = int(m[1]), min(int(m[2]), len(data) - 1)
            self.send_header("Content-Range", f"bytes {start}-{end}/{len(data)}")
            data = data[start:end + 1]
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


http.server.ThreadingHTTPServer(("127.0.0.1", int(sys.argv[2])), Handler).serve_forever()
