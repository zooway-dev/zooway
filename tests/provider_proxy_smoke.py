"""Exercise provider and endpoint egress against loopback-only proxy and model fixtures."""

import base64
import json
import secrets
import select
import socket
import threading
import unittest
from contextlib import ExitStack, contextmanager
from pathlib import Path
from socketserver import StreamRequestHandler, ThreadingTCPServer
from tempfile import TemporaryDirectory

from chat_chain_smoke import HOST, fake_deepseek, post, service


@contextmanager
def model_proxy(origin_port, backend_port, kind, username, password):
    # Route one authority to a specific loopback backend so the test can distinguish all three network paths.
    tunnels = []
    authority = f"{HOST}:{origin_port}"

    class Tunnel(StreamRequestHandler):
        def handle(self):
            self.connection.settimeout(7)
            try:
                accepted = self.http_connect() if kind == "http" else self.socks_connect()
                tunnels.append(accepted)
                if accepted:
                    with socket.create_connection((HOST, backend_port), timeout=7) as origin:
                        self.relay(origin)
            except (ConnectionError, TimeoutError):
                pass

        def http_connect(self):
            target = self.rfile.readline().split()
            fields = {}
            while (line := self.rfile.readline()) not in (b"\r\n", b""):
                name, value = line.split(b":", 1)
                fields[name.lower()] = value.strip()
            credentials = base64.b64encode(f"{username}:{password}".encode())
            ok = target[:2] == [b"CONNECT", authority.encode()] and fields.get(b"proxy-authorization") == b"Basic " + credentials
            self.wfile.write(b"HTTP/1.1 200 Connection established\r\n\r\n" if ok else
                             b"HTTP/1.1 407 Proxy Authentication Required\r\nContent-Length: 0\r\n\r\n")
            return ok

        def socks_connect(self):
            version, count = self.rfile.read(2)
            methods = self.rfile.read(count)
            if version != 5 or 2 not in methods:
                self.wfile.write(b"\x05\xff")
                return False
            self.wfile.write(b"\x05\x02")
            version, size = self.rfile.read(2)
            user = self.rfile.read(size)
            secret = self.rfile.read(self.rfile.read(1)[0])
            ok = version == 1 and user == username.encode() and secret == password.encode()
            self.wfile.write(b"\x01\x00" if ok else b"\x01\x01")
            if not ok:
                return False
            version, command, reserved, address_type = self.rfile.read(4)
            if address_type == 1:
                host = socket.inet_ntoa(self.rfile.read(4))
            elif address_type == 3:
                host = self.rfile.read(self.rfile.read(1)[0]).decode("ascii")
            else:
                return False
            port = int.from_bytes(self.rfile.read(2), "big")
            ok = (version, command, reserved, host, port) == (5, 1, 0, HOST, origin_port)
            self.wfile.write(bytes([5, 0 if ok else 2, 0, 1]) + bytes(6))
            return ok

        def relay(self, origin):
            peers = {self.connection: origin, origin: self.connection}
            while readable := select.select(list(peers), [], [], 7)[0]:
                for source in readable:
                    data = source.recv(16384)
                    if not data:
                        return
                    peers[source].sendall(data)

    with ThreadingTCPServer((HOST, 0), Tunnel) as listener:
        listener.daemon_threads = True
        thread = threading.Thread(target=listener.serve_forever, daemon=True)
        thread.start()
        try:
            yield listener.server_address[1], tunnels
        finally:
            listener.shutdown()
            thread.join()


class ProviderProxySmoke(unittest.TestCase):
    def test_remote_proxy_routing(self):
        self.check_routes("remote")

    def test_embedded_proxy_routing(self):
        self.check_routes("embedded")

    def check_routes(self, mode):
        with ExitStack() as resources:
            directory = resources.enter_context(TemporaryDirectory())
            origin = resources.enter_context(fake_deepseek())
            http_backend = resources.enter_context(fake_deepseek(keep_alive=True))
            socks_backend = resources.enter_context(fake_deepseek())
            user, password, key = (secrets.token_hex(12) for _ in range(3))
            http, http_tunnels = resources.enter_context(model_proxy(origin.server_port, http_backend.server_port, "http", user, password))
            socks, socks_tunnels = resources.enter_context(model_proxy(origin.server_port, socks_backend.server_port, "socks5", user, password))
            http_proxy = {"type": "http", "host": HOST, "port": http, "username-env": "PROXY_USER", "password-env": "PROXY_PASSWORD"}
            socks_proxy = {**http_proxy, "type": "socks5", "port": socks}
            endpoints = [{"id": name, "model": "wire", "api-key-env": "MODEL_KEY", **settings} for name, settings in (
                ("inherited", {}), ("overridden", {"proxy": socks_proxy}), ("direct", {"proxy": {"type": "direct"}}),
                ("rejected", {"proxy": {**http_proxy, "password-env": "WRONG_PROXY_PASSWORD"}}))]
            provider = {"id": "relay", "base-url": f"http://{HOST}:{origin.server_port}", "proxy": http_proxy,
                        "protocols": [{"id": "openai-chat", "usage-format": "deepseek"}], "endpoints": endpoints}
            models = [{"name": entry["id"], "chat-endpoint": entry["id"]} for entry in endpoints]
            config = {"protocol": {"providers": [provider]}, "gateway": {"models": models}}
            env = {"SPRING_APPLICATION_JSON": json.dumps(config), "MODEL_KEY": key,
                   "PROXY_USER": user, "PROXY_PASSWORD": password, "WRONG_PROXY_PASSWORD": "invalid"}
            if mode == "remote":
                protocol = resources.enter_context(service("protocol", env, directory))
                env = {"GATEWAY_PROTOCOL_MODE": mode, "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}",
                       "SPRING_APPLICATION_JSON": json.dumps({"gateway": {"models": models}})}
            gateway = resources.enter_context(service("gateway", env, directory))
            socks_backend.stream.allow_usage.set()
            for name, backend, streaming in (("inherited", http_backend, False), ("overridden", socks_backend, True), ("direct", origin, False)):
                self.check_call(gateway, backend, name, streaming, key)
            self.assertEqual((http_tunnels, socks_tunnels), ([True], [True]))
            body = {"model": "rejected", "messages": [{"role": "user", "content": "proxy failure"}]}
            with post(gateway, "/gateway/v1/chat/completions", body) as response:
                self.assertEqual(response.status, 502)
            self.assertEqual(http_tunnels, [True, False])
            self.assertTrue(all(backend.calls.empty() for backend in (origin, http_backend, socks_backend)), "rejected proxy reached a model")
            http_backend.keep_alive = False
            self.check_call(gateway, http_backend, "inherited", False, key)
            self.assertEqual(http_tunnels, [True, False], "the original credential should still reuse its tunnel")
            for path in Path(directory).rglob("*"):
                if path.suffix in (".log", ".jsonl"):
                    log = path.read_text(encoding="utf-8", errors="replace")
                    self.assertTrue(all(secret not in log for secret in (key, user, password)), "credential in logs")

    def check_call(self, gateway, origin, name, streaming, key):
        body = {"model": name, "messages": [{"role": "user", "content": name}], "stream": streaming}
        with post(gateway, "/gateway/v1/chat/completions", body, {"Proxy-Authorization": "Basic caller"}) as response:
            self.assertEqual(response.status, 200)
            if streaming:
                self.assertIn(b"[DONE]", response.read())
            else:
                self.assertEqual(json.load(response)["model"], name)
        _, wire, headers, _ = origin.calls.get(timeout=1)
        self.assertEqual(wire["model"], "wire")
        self.assertTrue(headers.get_all("Authorization") == ["Bearer " + key])
        self.assertIsNone(headers.get("Proxy-Authorization"))


if __name__ == "__main__":
    unittest.main()
