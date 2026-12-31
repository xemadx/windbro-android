#!/usr/bin/env python3
"""CI-only mock Windscribe CONNECT proxy (beta.17 reverse test).

The reverse chain dials the Windscribe leg THROUGH the Aether/WARP
tunnel, so a mock on the emulator's loopback is unreachable from
inside WARP. CI runs this proxy on the runner and exposes it via a
raw-TCP bore tunnel; the emulator then reaches it at a public
IP:port exactly like a real Windscribe proxy host, through Aether.

Behaviour mirrors the in-app debug MockProxy: CONNECT with auth is
logged, *.example.test authorities get a synthetic marker body
(plain for :80, self-signed TLS for :443), everything else is
relayed to the real destination (api.ipify.org probe, DoH, ...).
"""
import socket
import ssl
import sys
import threading

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 18080
CERT = sys.argv[2] if len(sys.argv) > 2 else None
KEY = sys.argv[3] if len(sys.argv) > 3 else None


def read_headers(conn):
    data = b""
    while b"\r\n\r\n" not in data and len(data) < 16384:
        chunk = conn.recv(1)
        if not chunk:
            break
        data += chunk
    return data.decode("latin1")


def copy(src, dst):
    try:
        while True:
            data = src.recv(8192)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    try:
        dst.shutdown(socket.SHUT_WR)
    except OSError:
        pass


def handle(client):
    try:
        client.settimeout(20)
        headers = read_headers(client)
        lines = headers.splitlines()
        if not lines:
            return
        parts = lines[0].split(" ")
        if len(parts) < 2 or parts[0] != "CONNECT":
            client.sendall(b"HTTP/1.1 405 Method Not Allowed\r\n"
                           b"Content-Length: 0\r\n\r\n")
            return
        authority = parts[1]
        host, _, port_s = authority.rpartition(":")
        host = host.strip("[]")
        target_port = int(port_s) if port_s.isdigit() else 443
        has_auth = "proxy-authorization:" in headers.lower()
        print(f"mock CONNECT {authority} auth={has_auth}", flush=True)
        client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
        synthetic = (host.endswith(".example.test")
                     or host == "example.test"
                     or host.startswith("203.0.113.")
                     or host.startswith("198.51.100."))
        if not synthetic:
            upstream = socket.create_connection((host, target_port), 15)
            upstream.settimeout(20)
            t = threading.Thread(target=copy, args=(client, upstream),
                                 daemon=True)
            t.start()
            copy(upstream, client)
            t.join(5)
            upstream.close()
            return
        body = f"BADBAN-TUNNEL-OK CONNECT={authority} AUTH={str(has_auth).lower()}"
        response = (f"HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n"
                    f"Content-Length: {len(body)}\r\n"
                    f"Connection: close\r\n\r\n{body}").encode()
        if target_port == 443 and CERT and KEY:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(CERT, KEY)
            tls = ctx.wrap_socket(client, server_side=True)
            read_headers(tls)
            tls.sendall(response)
            tls.close()
        else:
            read_headers(client)
            client.sendall(response)
    except Exception as e:  # noqa: BLE001 - CI harness, log and drop
        print(f"mock handle failed: {e}", flush=True)
    finally:
        try:
            client.close()
        except OSError:
            pass


def main():
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", PORT))
    server.listen(50)
    print(f"mock proxy listening on 127.0.0.1:{PORT}", flush=True)
    while True:
        client, _ = server.accept()
        threading.Thread(target=handle, args=(client,),
                         daemon=True).start()


if __name__ == "__main__":
    main()
