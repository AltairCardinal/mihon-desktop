import http.server
import os
from pathlib import Path
import select
import socket
import socketserver
import ssl
import subprocess
import threading


HOST = "mihon-source-browser-fixture.local"


class Origin(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        sid = [part.strip() for part in self.headers.get("Cookie", "").split(";")
               if part.strip().partition("=")[0] == "sid"]
        authenticated = sid == ["sid=browser"]
        if self.path == "/login":
            body = b"<html><body><script>fetch('/browser-check')</script></body></html>"
            status = 200
        elif self.path in ("/browser-check", "/protected"):
            body = b""
            status = 200 if authenticated else 401
        else:
            body = b""
            status = 404

        if self.path in ("/login", "/browser-check", "/protected"):
            print(self.path, status, flush=True)
        self.send_response(status)
        if self.path == "/login":
            self.send_header(
                "Set-Cookie", "sid=browser; Path=/; Max-Age=3600; HttpOnly; SameSite=Strict"
            )
            self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


class Proxy(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(8)
        request = self.rfile.readline(1024).split()
        target = f"{HOST}:{self.server.origin_port}".encode("ascii")
        if len(request) != 3 or request[:2] != [b"CONNECT", target]:
            self.wfile.write(b"HTTP/1.1 403 Forbidden\r\n\r\n")
            return

        for _ in range(64):
            line = self.rfile.readline(4096)
            if line == b"\r\n":
                break
            if not line or not line.endswith(b"\r\n"):
                return
        else:
            return

        print("CONNECT", flush=True)
        with socket.create_connection(("127.0.0.1", self.server.origin_port), timeout=8) as upstream:
            self.wfile.write(b"HTTP/1.1 200 Connection established\r\n\r\n")
            streams = [self.connection, upstream]
            while True:
                ready, _, _ = select.select(streams, [], [], 8)
                if not ready:
                    return
                for source in ready:
                    try:
                        data = source.recv(65536)
                        if not data:
                            return
                        other = upstream if source is self.connection else self.connection
                        other.sendall(data)
                    except OSError:
                        return


def openssl(*args):
    subprocess.run(
        ["/usr/bin/openssl", *args],
        check=True, timeout=15, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )


def main():
    os.umask(0o077)
    Path("openssl.cnf").write_text(
        "[req]\ndistinguished_name=dn\n[dn]\n"
        "[root]\nbasicConstraints=critical,CA:TRUE\nkeyUsage=critical,keyCertSign,cRLSign\n"
        "[leaf]\nbasicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\n"
        "extendedKeyUsage=serverAuth\nsubjectAltName=DNS:" + HOST + "\n",
        encoding="ascii",
    )
    openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
            "-sha256", "-subj", "/CN=Mihon Fixture CA", "-config", "openssl.cnf", "-extensions", "root",
            "-keyout", "ca.key", "-out", "ca.pem")
    openssl("req", "-new", "-newkey", "rsa:2048", "-nodes", "-sha256",
            "-subj", "/CN=" + HOST, "-config", "openssl.cnf", "-keyout", "key.pem", "-out", "leaf.csr")
    openssl("x509", "-req", "-in", "leaf.csr", "-CA", "ca.pem", "-CAkey", "ca.key",
            "-set_serial", "1", "-days", "1", "-sha256", "-extfile", "openssl.cnf", "-extensions", "leaf",
            "-out", "cert.pem")
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain("cert.pem", "key.pem")

    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Origin) as origin:
        origin.socket = tls.wrap_socket(origin.socket, server_side=True)
        with socketserver.ThreadingTCPServer(("127.0.0.1", 0), Proxy) as proxy:
            proxy.daemon_threads = True
            proxy.origin_port = origin.server_port
            for server in (origin, proxy):
                threading.Thread(target=server.serve_forever, daemon=True).start()
            Path("ports.tmp").write_text(
                f"{origin.server_port} {proxy.server_address[1]}\n", encoding="ascii"
            )
            Path("ports.tmp").replace("ports")
            threading.Event().wait()


if __name__ == "__main__":
    main()
