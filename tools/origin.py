"""Controlled HTTP origin for the separate Axiom Probe app on Android Emulator."""
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit


class Origin(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def do_GET(self):
        url = urlsplit(self.path)
        page = parse_qs(url.query).get('page', ['1'])[0]
        items = ['oak', 'lime'] if page == '1' else ['pine', 'fir']
        if url.path != '/items':
            items = [url.path]
        data = json.dumps(dict(page=page, items=items)).encode()
        if url.path == '/large':
            # Long single-line JSON and an intentionally incomplete cookie for
            # the emulator's passive checks. No live account or real secret.
            data = b'{"notice":"synthetic fixture","items":[' + b','.join([b'"0123456789a"'] * 27000) + b']}\n'
        self.send_response(200)
        if url.path == '/large':
            self.send_header('Set-Cookie', 'sessionid=fixture; Path=/')
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)


if __name__ == '__main__':
    ThreadingHTTPServer(('127.0.0.1', 8888), Origin).serve_forever()
