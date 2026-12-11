"""Fixed compute smoke workload; no shell/exec, token reflection or arbitrary filesystem API."""
import json
import os
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit


def response():
    return {'contract': 'toy-compute-v1', 'result': sum(range(11)),
            'username': os.environ.get('SCISERVER_USER_NAME', '')}


class Probe(BaseHTTPRequestHandler):
    base = '/'

    def do_GET(self):
        if urlsplit(self.path).path.rstrip('/') != self.base.rstrip('/'):
            self.send_error(404)
            return
        data = json.dumps(response()).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *_args):
        pass  # Never log cookies, tokens, query parameters or request headers.


if __name__ == '__main__':
    Probe.base = sys.argv[1] if len(sys.argv) > 1 else '/'
    ThreadingHTTPServer(('0.0.0.0', 8888), Probe).serve_forever()
