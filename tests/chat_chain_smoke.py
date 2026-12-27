"""Offline Gateway -> Protocol -> DeepSeek API smoke tests.

Package gateway and protocol first, set JAVA_HOME to JDK 21, then run
python tests/chat_chain_smoke.py. All three listeners use loopback ports.
"""

import base64
import gzip
import http.client
import io
import json
import os
import queue
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor, wait
from contextlib import ExitStack, closing, contextmanager
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from itertools import product
from pathlib import Path
from unittest.mock import patch
from urllib.parse import quote

from runtime_catalog_fixture import catalog_environment, fixture_headers, request_body
from smoke_cluster import ClusterCase, SharedLast, share_cluster


ROOT = Path(__file__).resolve().parents[1]
HOST = "127.0.0.1"
PUBLIC_MODEL = "smoke-public-model"
VENDOR_MODEL = "smoke-vendor-model"
UPSTREAM_ID = "chatcmpl-smoke"
GATEWAY_TEST_TIMEOUT = 6
CALLER_CONTEXT = {"X-Request-Id": "forged-native-request", "X-Attempt-Id": "forged-native-attempt",
                  "X-Request-Deadline-Ms": "1", "request-id": "forged-provider-request",
                  "x-ds-trace-id": "forged-vendor-trace", "X-Gateway-Public-Model": "forged-public-model",
                  "X-Gateway-Endpoint-Id": "forged-endpoint",
                  "X-Gateway-Request-Profile": "forged-validation-profile", "X-Gateway-Failover": "unexpected_event_stream"}
USAGE = {
    "prompt_tokens": 100, "prompt_cache_hit_tokens": 80, "prompt_cache_miss_tokens": 20,
    "completion_tokens": 12, "completion_tokens_details": {"reasoning_tokens": 4},
    "total_tokens": 112,
}
STREAM_USAGE = {
    **USAGE,
    "vendor_details": {"unit": "令牌", "counts": [0, 1]},
}
TOKEN_FIELDS = ("inputTokens", "cacheHitTokens", "cacheMissTokens", "outputTokens", "totalTokens")
FULL_ACCOUNT = {
    "status": "consistent", "inputTokens": 100, "cacheHitTokens": 80, "cacheMissTokens": 20,
    "outputTokens": 12, "totalTokens": 112, "derived": [],
}
PUBLIC_PROVENANCE = {"publicModel": PUBLIC_MODEL, "providerId": "deepseek-official",
                     "outboundModel": VENDOR_MODEL, "reportedModel": VENDOR_MODEL}
UNKNOWN_ACCOUNT = {**dict.fromkeys(TOKEN_FIELDS), "status": "unknown", "derived": []}
ERROR_MESSAGE = [{"role": "user", "content": "return a test 429"}]
ERROR_RESPONSE = {"error": {"code": "fixture_rate_limit", "message": "upstream test rate limit"}}
NATIVE_PATHS = {"responses": "/responses", "messages": "/anthropic/v1/messages"}
NATIVE_IDS = {"responses": "resp-smoke", "messages": "msg-smoke"}
NATIVE_USAGE = {
    "responses": {"input_tokens": 15, "input_tokens_details": {"cached_tokens": 9}, "output_tokens": 4,
                  "output_tokens_details": {"reasoning_tokens": 2}, "total_tokens": 19},
    "messages": {"input_tokens": 8, "cache_read_input_tokens": 13, "cache_creation_input_tokens": 3,
                 "output_tokens": 7},
}
NATIVE_ACCOUNT = {
    "responses": {"status": "consistent", "inputTokens": 15, "cacheHitTokens": 9, "cacheMissTokens": 6,
                  "outputTokens": 4, "totalTokens": 19},
    "messages": {"status": "consistent", "inputTokens": 24, "cacheHitTokens": 13, "cacheMissTokens": 11,
                 "cacheWriteTokens": 3, "outputTokens": 7, "totalTokens": 31},
}
HEARTBEAT = b": heartbeat\r\n\r\n"


def native_request(api, text, *, stream=False):
    content = [{"type": "input_text" if api == "responses" else "text", "text": text}]
    user = {"role": "user", "content": content}
    if api == "responses":
        return {"model": PUBLIC_MODEL, "input": [user], "max_output_tokens": 32, "store": False, "stream": stream}
    return {"model": PUBLIC_MODEL, "messages": [user], "max_tokens": 32, "system": "fixture rules", "stream": stream}


def native_reply(api, text="local reply"):
    base = {"id": NATIVE_IDS[api], "model": VENDOR_MODEL, "metadata": {"model": VENDOR_MODEL}}
    if api == "responses":
        output = [{"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": text}]}]
        return {**base, "object": "response", "status": "completed", "output": output, "usage": NATIVE_USAGE[api]}
    return {**base, "type": "message", "role": "assistant", "content": [{"type": "text", "text": text}],
            "stop_reason": "end_turn", "usage": NATIVE_USAGE[api]}


def sse_frame(event, **fields):
    data = json.dumps({"type": event, **fields}, ensure_ascii=False)
    return f"event: {event}\r\ndata: {data}\r\n\r\n".encode()


def native_frames(api, terminal):
    if api == "responses":
        base = {"id": NATIVE_IDS[api], "object": "response", "model": VENDOR_MODEL}
        first = sse_frame("response.created", sequence_number=0, response={**base, "status": "in_progress"})
        first = first.replace(b', "response":', b',\r\ndata: "response":', 1)
        if terminal == "error":
            return first, [sse_frame("error", sequence_number=1, code="server_error", message="fixture failure")]
        if terminal == "response.completed":
            final = native_reply(api, "原生" + "r" * (300 * 1024))
        elif terminal == "response.incomplete":
            final = {**base, "status": "incomplete", "incomplete_details": {"reason": "max_output_tokens"},
                     "usage": NATIVE_USAGE[api]}
        else:
            final = {**base, "status": "failed", "error": {"code": "server_error", "message": "fixture failure"}}
        delta = sse_frame("response.output_text.delta", sequence_number=1, delta=f'model="{VENDOR_MODEL}"',
                          response={"model": VENDOR_MODEL})
        return first, [delta, sse_frame(terminal, sequence_number=2, response=final)]

    start = {"id": NATIVE_IDS[api], "type": "message", "role": "assistant", "model": VENDOR_MODEL,
             "content": [], "usage": {**NATIVE_USAGE[api], "output_tokens": 1}}
    first = b": provider metadata\r\nid: event-1\r\nretry: 750\r\n" + sse_frame("message_start", message=start)
    if terminal == "error":
        return first, [sse_frame("error", error={"type": "overloaded_error", "message": "fixture failure"})]
    if terminal == "eof":
        return first, []
    deltas = [sse_frame("message_delta", delta={"stop_reason": reason},
                        usage={"output_tokens": count, "cache_read_input_tokens": None})
              for count, reason in ((3, None), (7, "end_turn"))]
    text = sse_frame(
        "content_block_delta", index=0, delta={"type": "text_delta", "text": VENDOR_MODEL, "model": VENDOR_MODEL},
    )
    return first, [text, *deltas, sse_frame("message_stop")]


class StreamGate:
    def __init__(self):
        self.force_sse_status = None
        self.reject_stream_options = False
        self.allow_first = threading.Event()
        self.allow_first.set()
        self.allow_usage = threading.Event()
        self.peer_closed = threading.Event()
        self.heartbeats = 0


class DeepSeekHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    read_body = request_body

    def send_upstream_headers(self, default):
        value = self.server.content_types.get(default, default)
        if value is not None:
            self.send_header("Content-Type", value)
        name = self.server.request_id_headers.get(self.path)
        if name:
            self.send_header(name, self.upstream_request_id)

    def send_json(self, status, value, *, gzip_body=False):
        body = value if isinstance(value, bytes) else json.dumps(value).encode()
        self.send_response(status)
        self.send_upstream_headers("application/json")
        if gzip_body:
            body = gzip.compress(body, mtime=0)
            self.send_header("Content-Encoding", "gzip")
        self.send_header("Content-Length", str(len(body)))
        if not self.server.keep_alive:
            self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def send_chunk(self, body):
        self.wfile.write(f"{len(body):x}\r\n".encode() + body + b"\r\n")
        self.wfile.flush()

    def send_native_stream(self, first, tail):
        self.send_response(200)
        self.send_upstream_headers("text/event-stream")
        self.send_header("Transfer-Encoding", "chunked")
        self.send_header("Connection", "close")
        self.end_headers()
        gate = self.server.stream
        try:
            self.send_chunk(first)
            while not gate.allow_usage.wait(timeout=0.08):
                self.send_chunk(HEARTBEAT)
            for event in tail:
                for offset in range(0, len(event), 16384):
                    self.send_chunk(event[offset:offset + 16384])
            self.wfile.write(b"0\r\n\r\n")
        except ConnectionError:
            gate.peer_closed.set()

    def do_POST(self):
        body = json.loads(self.read_body())
        self.upstream_request_id = "mock-http-" + secrets.token_hex(12)
        # BaseHTTPRequestHandler collapses a leading '//' in self.path. Check the actual wire target.
        self.server.calls.put((self.requestline.split()[1], body, self.headers, self.upstream_request_id))
        self.server.request_messages.put(body.get("messages", body.get("input")))
        if body.get("fixture_drop_connection"):
            self.close_connection = True
            return
        if self.server.truncated_error is not None:
            self.send_response(self.server.truncated_error)
            self.send_upstream_headers("application/json")
            self.send_header("Content-Length", "120")
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(b'{"error":')
            self.close_connection = True
            return
        if self.path not in ("/chat/completions", *NATIVE_PATHS.values()):
            self.send_json(404, {"error": {"message": "unknown fixture path"}})
            return
        if body.get("stream") is True and self.server.native_stream is not None:
            self.send_native_stream(*self.server.native_stream)
            return
        if self.server.unfinished_json is not None:
            prefix, peer_closed = self.server.unfinished_json
            self.send_response(200)
            self.send_upstream_headers("application/json")
            self.send_header("Content-Length", str(len(prefix) + 2))  # Withhold the closing ]}.
            self.send_header("Connection", "close")
            self.end_headers()
            self.connection.settimeout(12)
            try:
                self.wfile.write(prefix)
                self.wfile.flush()
                if self.connection.recv(1) == b"":
                    peer_closed.set()
            except ConnectionError:
                peer_closed.set()
            except socket.timeout:
                pass  # Only a close from Protocol counts as a released connection.
            return
        if self.server.json_reply is not None:
            status, reply = self.server.json_reply
            self.send_json(status, reply, gzip_body=status == 200)
            return
        if self.path != "/chat/completions":
            self.send_json(500, {"error": {"message": "missing native fixture response"}})
            return
        if body.get("messages") == ERROR_MESSAGE:
            self.send_json(429, ERROR_RESPONSE)
            return

        base = {"id": UPSTREAM_ID, "created": 1710000000, "model": self.server.reported_model or body["model"]}
        gate = self.server.stream
        if not body.get("stream") and gate.force_sse_status is None:
            if not self.server.allow_json.wait(timeout=12):
                return
            choice = {"index": 0, "message": {"role": "assistant", "content": "hello"}, "finish_reason": "stop"}
            self.send_json(200, {**base, "object": "chat.completion", "choices": [choice], "usage": USAGE},
                           gzip_body=True)
            return

        if gate.reject_stream_options and "stream_options" in body:
            self.send_json(400, {"error": {"message": "stream_options is unsupported"}})
            return
        self.send_response(gate.force_sse_status if gate.force_sse_status is not None else 200)
        self.send_upstream_headers("text/event-stream")
        self.send_header("Transfer-Encoding", "chunked")
        self.send_header("Connection", "close")
        self.end_headers()
        base["object"] = "chat.completion.chunk"
        choice = {"index": 0, "delta": {"role": "assistant", "content": "first token"}, "finish_reason": None}
        first = ("data: " + json.dumps({**base, "choices": [choice]}) + "\r\n\r\n").encode()
        # Exercise both a final content event with usage and the usage-only variant.
        choices = [] if body.get("stream_options") else [{"index": 0, "delta": {}, "finish_reason": "stop"}]
        usage = ("data: " + json.dumps({**base, "choices": choices, "usage": STREAM_USAGE}, ensure_ascii=False)
                 + "\r\n\r\n").encode()
        split = usage.index("令".encode()) + 1
        try:
            if not gate.allow_first.wait(timeout=10):
                return
            self.send_chunk(first[:3])
            self.send_chunk(first[3:])
            # Heartbeats keep the connection active while only the test can release usage.
            while not gate.allow_usage.wait(timeout=0.08):
                self.send_chunk(HEARTBEAT)
                gate.heartbeats += 1
            # Split one UTF-8 code point, then pack the end of usage and [DONE] in one chunk.
            if gate.reject_stream_options:
                self.send_chunk(b"data: [DONE]\r\n\r\n")
            else:
                self.send_chunk(usage[:split])
                self.send_chunk(usage[split:] + b"data: [DONE]\r\n\r\n")
            self.wfile.write(b"0\r\n\r\n")
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            gate.peer_closed.set()
            self.close_connection = True


def reset_deepseek(server):
    server.calls = queue.Queue()
    server.content_types = {}
    server.request_id_headers = {"/chat/completions": "x-ds-trace-id", NATIVE_PATHS["messages"]: "request-id",
                                 NATIVE_PATHS["responses"]: "x-request-id"}
    server.stream = StreamGate()
    server.allow_json = threading.Event()
    server.allow_json.set()
    server.request_messages = queue.SimpleQueue()
    server.json_reply = None
    server.reported_model = None
    server.unfinished_json = None
    server.truncated_error = None
    server.native_stream = None


@contextmanager
def fake_deepseek(*, keep_alive=False):
    with ThreadingHTTPServer((HOST, 0), DeepSeekHandler) as server:
        server.keep_alive = keep_alive
        reset_deepseek(server)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.allow_json.set()
            server.stream.allow_usage.set()
            server.shutdown()
            thread.join()


@contextmanager
def service_directory():
    temp_root = Path(tempfile.gettempdir()).resolve()
    directory = tempfile.mkdtemp(dir=temp_root)
    try:
        yield directory
    except BaseException:
        print(f"Retained service directory after failure: {directory}", file=sys.stderr, flush=True)
        raise
    else:
        # Windows can retain a directory handle briefly after Process.wait(). Python 3.10's TemporaryDirectory
        # recursively retries a locked root in its error handler. Keep the time limit and preserve the path on failure.
        deadline = time.monotonic() + 6
        while True:
            try:
                if Path(directory).resolve().parent != temp_root:
                    raise RuntimeError(f"Service test directory moved outside {temp_root}")
                shutil.rmtree(directory)
                break
            except (PermissionError, NotADirectoryError):
                if os.name != "nt" or time.monotonic() >= deadline:
                    raise
                time.sleep(.1)


class PendingListener:
    """Reserve the address an earlier producer needs while its target is offline."""

    def __init__(self, stack):
        self.hold = stack.enter_context(socket.socket())
        self.hold.bind((HOST, 0))  # No listen: offline clients still get connection refused.
        self.port = self.hold.getsockname()[1]

    def handoff(self):
        # Linux lets a reuse-enabled JVM listener bind over a non-listening
        # reuse-enabled socket. Keep the port out of the ephemeral allocator
        # throughout startup. Elsewhere release it immediately before launch.
        if sys.platform.startswith("linux"):
            self.hold.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        else:
            self.hold.close()
        return self.port


@contextmanager
def service(module, config, directory, *, include_test_classes=False, controlled_shutdown=False, port=None, real_catalog=False,
            catalog_providers=None, wait_ready=False):
    jars = list((ROOT / module / "target").glob(f"{module}-*.jar"))
    jars = [p for p in jars if not p.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar"))]
    if len(jars) != 1:
        raise RuntimeError(f"Expected one executable JAR in {module}/target. Run Maven clean package first.")
    java_home = os.environ.get("JAVA_HOME")
    java = str(Path(java_home) / "bin" / "java") if java_home else shutil.which("java")
    if not java:
        raise RuntimeError("Set JAVA_HOME to a JDK 21 installation.")
    # Let the JVM bind its own listener. Closing a temporary socket before
    # launch let another script's mock receive the operator bootstrap.
    if port is None:
        port = 0
    # Pass only OS process essentials. Caller credentials, proxies and Spring overrides stay out.
    keys = ("PATH", "SystemRoot", "WINDIR", "SystemDrive", "TEMP", "TMP", "TMPDIR", "LANG")
    env = {k: os.environ[k] for k in keys if k in os.environ}
    if controlled_shutdown:
        classes = ROOT / "gateway" / "target" / "test-classes"
        if not (classes / "org/zooway/smoke/ShutdownApplicationKt.class").is_file():
            raise RuntimeError("Package gateway with test compilation to build the shutdown test launcher.")
        launch = [f"-Dloader.path={classes}", "-Dloader.main=org.zooway.smoke.ShutdownApplicationKt",
                  "-cp", str(jars[0]), "org.springframework.boot.loader.launch.PropertiesLauncher",
                  f"org.zooway.{module}.{module.capitalize()}Application"]
    elif include_test_classes:
        classes = ROOT / module / "target" / "test-classes"
        if not classes.is_dir():
            raise RuntimeError(f"Missing {module}/target/test-classes. Run Maven package with test compilation.")
        launch = [f"-Dloader.path={classes}", "-cp", str(jars[0]),
                  "org.springframework.boot.loader.launch.PropertiesLauncher"]
    else:
        launch = ["-jar", str(jars[0])]
    log = Path(directory) / f"{module}.log"
    with catalog_environment(module, config, real_catalog=real_catalog, catalog_providers=catalog_providers) as fixture:
        settings, register = fixture
        env.update(settings, SERVER_ADDRESS=HOST, SERVER_PORT=str(port))
        # With server.port=0 the default lease identity would collide across pods.
        if module == "gateway" and port == 0 and "ZOOWAY_INSTANCE_ID" not in env:
            env.setdefault("GATEWAY_PREPAID_LEASE_POD_ID", Path(directory).name[:96] + "-" + secrets.token_hex(8))
        cpu_limit = int(os.environ.get("SMOKE_JVM_PROCESSORS", "0"))
        jvm_options = [f"-XX:ActiveProcessorCount={cpu_limit}"] if cpu_limit > 0 else []
        with log.open("wb") as output:
            process = subprocess.Popen([java, *jvm_options, *launch], env=env, cwd=directory,
                                       stdin=subprocess.PIPE if controlled_shutdown else subprocess.DEVNULL,
                                       stdout=output, stderr=subprocess.STDOUT)
        try:
            # The embedded Gateway starts a servlet context and applies database migrations before its public listener.
            deadline = time.monotonic() + (120 if module == "gateway" and real_catalog else 60)
            port = wait_for_listener(module, process, log, port, wait_ready, deadline)
            if register is not None:
                register(port)
            embeds_control = module == "gateway" and real_catalog and config.get("GATEWAY_CONTROL_MODE", "embedded") == "embedded"
            if (module == "control" or embeds_control) and config.get("CONTROL_ACCOUNTS_ADMIN_TOKEN"):
                from accounts_smoke import fixture_operator
                fixture_operator(port,config["CONTROL_ACCOUNTS_ADMIN_TOKEN"])
            yield (port, process) if controlled_shutdown else port
        finally:
            if controlled_shutdown and not process.stdin.closed:
                process.stdin.close()
            if process.poll() is None:
                if not controlled_shutdown:
                    process.terminate()
                try:
                    process.wait(timeout=6)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def wait_for_listener(module, process, log, expected, check_health, deadline):
    # The embedded servlet may come up before Gateway's public Netty listener.
    # Even a fixed restart port must be confirmed by this JVM, not by a TCP probe alone.
    server = "Tomcat" if module == "control" else "Netty"
    bound = None
    while time.monotonic() < deadline and process.poll() is None:
        if bound is None:
            _, marker, tail = log.read_text(encoding="utf-8", errors="replace").rpartition(f"{server} started on port ")
            number, space, _ = tail.partition(" ")
            if marker and space and number.isascii() and number.isdecimal():
                bound = int(number)
                if expected and expected != bound:
                    raise RuntimeError(f"{module} bound a different port than requested")
        if bound and node_ready(bound, check_health):
            return bound
        time.sleep(0.1)
    tail = log.read_text(encoding="utf-8", errors="replace")[-2500:]
    raise RuntimeError(f"{module} failed to start.\n{tail}")


def node_ready(port, check_health):
    try:
        if not check_health:
            with socket.create_connection((HOST, port), timeout=0.4):
                return True
        with closing(http.client.HTTPConnection(HOST, port, timeout=1)) as connection:
            connection.request("GET", "/readyz")
            with connection.getresponse() as response:
                response.read()
                return response.status == 200
    except (OSError, http.client.HTTPException):
        return False


def start_node(stack, root, module, label, config, *, controlled_shutdown=False, port=0,
               real_catalog=False, wait_ready=True):
    """Real Control clusters can bind port 0. Mock catalogs and readiness tests use service directly."""
    folder = root / label
    folder.mkdir()
    return stack.enter_context(service(module, config, folder, port=port, controlled_shutdown=controlled_shutdown,
                                       wait_ready=wait_ready, real_catalog=real_catalog))


def gateway_pair(root, protocol_env, embedded_env, remote_env, *, controlled_protocol=False, controlled_gateways=False):
    def gateway(stack, label, env):
        config = dict(env)
        if controlled_gateways:
            # The restarted process must keep its original lease owner and recovery directory.
            config.setdefault("GATEWAY_PREPAID_LEASE_POD_ID", label + "-" + secrets.token_hex(8))
            config["ZOOWAY_LOG_DIR"] = str(root / label / "logs")
        node = start_node(stack, root, "gateway", label, config, controlled_shutdown=controlled_gateways)
        return (*node, config) if controlled_gateways else node

    def remote(stack, protocol):
        port = protocol[0] if controlled_protocol else protocol
        return gateway(stack, "remote", {**remote_env, "GATEWAY_PROTOCOL_MODE": "remote",
                                         "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{port}"})

    return parallel_gateways(
        lambda stack: gateway(stack, "embedded", embedded_env),
        lambda stack: start_node(stack, root, "protocol", "protocol", protocol_env,
                                 controlled_shutdown=controlled_protocol),
        remote)


@contextmanager
def parallel_gateways(start_embedded, start_protocol, start_remote):
    """Start embedded alongside Protocol, then remote as soon as Protocol is ready."""
    # Each startup owns its own stack. Always join a partial startup before closing either
    # Gateway, and keep Protocol available until both Gateways have drained.
    left, right = ExitStack(), ExitStack()
    with ExitStack() as services, ThreadPoolExecutor(max_workers=1) as worker:
        embedded = worker.submit(start_embedded, left)
        try:
            protocol = start_protocol(services)
            remote = start_remote(right, protocol)
            yield embedded.result(), remote, protocol
        finally:
            wait([embedded])  # Protocol may have failed while the other thread was still starting.
            closing_left = worker.submit(left.close)
            try:
                right.close()
            finally:
                closing_left.result()


@contextmanager
def post(port, path, body, headers=None):
    with closing(http.client.HTTPConnection(HOST, port, timeout=10)) as connection:
        connection.request("POST", path, body if isinstance(body, bytes) else json.dumps(body).encode(),
                           {"Content-Type": "application/json", **fixture_headers(port, headers)})
        with connection.getresponse() as response:
            yield response


def endpoint_catalog(*entries):
    providers = {}
    for entry in entries:
        provider = providers.setdefault(entry["providerId"], {"id": entry["providerId"], "base-url": entry["base-url"],
                                                            "protocols": [], "endpoints": []})
        protocol = {"id": entry["protocol"], "usage-format": entry["usage-format"]}
        if protocol not in provider["protocols"]:
            provider["protocols"].append(protocol)
        endpoint = {k: v for k, v in entry.items() if k not in ("providerId", "base-url", "protocol", "usage-format")}
        provider["endpoints"].append({**endpoint, "protocols": [entry["protocol"]]})
    return {"providers": list(providers.values())}


def post_endpoint(port, endpoint_id, body, request_id, *, path="/internal/chat/completions"):
    headers = {"X-Request-Id": request_id, "X-Attempt-Id": "dispatch-attempt",
               "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 30000), "X-Gateway-Endpoint-Id": quote(endpoint_id, safe="")}
    return post(port, path, {"model": PUBLIC_MODEL, **body}, headers)


def sse_data(response):
    lines = []
    for raw in response:
        line = raw.decode().rstrip("\r\n")
        if not line and lines:
            yield "\n".join(lines)
            lines = []
        elif line.startswith("data:"):
            lines.append(line[5:].removeprefix(" "))


def read_sse_frame(response):
    lines = []
    while line := response.readline():
        lines.append(line)
        if line in (b"\r\n", b"\n"):
            return b"".join(lines)
    if lines:
        raise AssertionError("incomplete SSE event")
    return b""


def attempt_records(log, event, request_id):
    key = f"{event} requestId={request_id} attemptId="
    return [line.partition(key)[2].strip() for line in log.splitlines(keepends=True)
            if line.endswith("\n") and key in line]


def inference_bytes(row):
    data = base64.b64decode(row["body"], validate=True)
    if "bodyEncoding" not in row:
        return data
    assert row["bodyEncoding"] == "gzip", row["bodyEncoding"]
    with gzip.GzipFile(fileobj=io.BytesIO(data)) as reader:
        raw = reader.read(192 * 1024 + 1)
    assert len(raw) <= 192 * 1024
    return raw


def inference_frames(row):
    if row.get("event") != "sse_block":
        if "bodyEncoding" in row:
            row = dict(row, body=base64.b64encode(inference_bytes(row)).decode("ascii"))
            del row["bodyEncoding"]
        yield row
        return
    header = {field: row[field] for field in ("schemaVersion", "service", "requestId", "attemptId")}
    for frame in row["frames"]:
        yield dict(header, event="sse_chunk", piece=0, complete=True, **frame)


def jsonl_rows(directory, stream, *, parse_float=float):
    events = []
    for path in directory.rglob(stream + "*.jsonl"):
        # An active appender may still be writing its last line.
        for line in path.read_bytes().splitlines(keepends=True):
            if line.endswith(b"\n"):
                row = json.loads(line, parse_float=parse_float)
                if stream == "inference":
                    events.extend(inference_frames(row))
                else:
                    events.append(row)
    return events


def check_log_context(log, ids, messages):
    prefix = f"[{ids}]"
    scoped = [line.partition(prefix)[2] for line in log.splitlines() if prefix in line]
    for message in messages:
        count = sum(message in line for line in scoped)
        if count != 1:
            raise AssertionError(f"Expected one '{message}' after MDC prefix {prefix}, found {count}")


def run_report(files, counts, exit_code, provider_id=None):
    hit, miss, output = counts
    command = [sys.executable, "-I", str(ROOT / "tools" / "reconcile_tokens.py"), *map(str, files),
               "--cache-hit", str(hit), "--cache-miss", str(miss), "--output", str(output)]
    if provider_id is not None:
        command.extend(["--provider", provider_id])
    result = subprocess.run(command, capture_output=True, encoding="utf-8", timeout=10)
    if result.returncode != exit_code:
        raise AssertionError(f"Reconciliation exited with {result.returncode}. {result.stderr or result.stdout}")
    return json.loads(result.stdout)


class ReconciliationCliSmoke(unittest.TestCase):
    def test_received_trace_reads_only_committed_complete_lines(self):
        with tempfile.TemporaryDirectory() as tmp:
            instance = Path(tmp) / "http-706f64"
            instance.mkdir()
            trace = instance / ("trace." + "a" * 64 + ".jsonl")
            def event(attempt):
                row = {"schemaVersion": 2, "service": "protocol", "event": "upstream_attempt_finished",
                       "requestId": "请求", "attemptId": attempt, "providerId": "deepseek-official", "endpointId": "ds-flash", "streaming": False,
                       "reason": "complete", "usage": {}, "reconciliation": {"status": "consistent", "providerId": "deepseek-official",
                       "cacheHitTokens": 2, "cacheMissTokens": 3, "outputTokens": 1}}
                return (json.dumps(row, ensure_ascii=False) + "\n").encode()

            first, second = event("a"), event("b")
            trace.write_bytes(first + second)
            # A batch can end inside a UTF-8 character, and the physical tail can already contain a full event.
            for offset in (len(first), len(first) + second.index("请".encode()) + 1, len(first + second) - 1):
                trace.with_suffix(".offset").write_bytes(f"{offset}\n".encode())
                report = run_report([trace, trace], (2, 3, 1), 0)
                self.assertEqual(report["confirmedAttempts"], 1)
            trace.with_suffix(".offset").write_bytes(f"{len(first + second)}\n".encode())
            self.assertEqual(run_report([trace, trace], (4, 6, 2), 0)["confirmedAttempts"], 2)

    def test_mixed_providers_and_overlapping_logs(self):
        def terminal(request, attempt, provider, counts, **fields):
            hit, miss, output = counts
            record = {"status": "consistent", "providerId": provider, "endpointId": "demo",
                      "cacheHitTokens": hit, "cacheMissTokens": miss, "outputTokens": output, **fields}
            return (f"json_attempt_usage requestId={request} attemptId={attempt} reason=complete "
                    f"reconciliation={json.dumps(record)} usage={{}}")

        with tempfile.TemporaryDirectory() as tmp:
            mixed = Path(tmp) / "mixed.log"
            mixed.write_text("\n".join([
                "attempt_started requestId=same attemptId=a providerId=deepseek-official endpointId=demo",
                terminal("same", "a", "deepseek-official", (2, 3, 1), providerResponseId="resp-a", outboundModel="ep-A"),
                terminal("orphan", "b", "deepseek-official", (1, 1, 0)),
                terminal("same", "a", "example", (7, 1, 4)),
                terminal("orphan", "b", "example", (1, 1, 1)),
                "attempt_started requestId=example-wait attemptId=c providerId=example endpointId=demo",
            ]), encoding="utf-8")
            default = run_report([mixed, mixed], (3, 4, 1), 0)
            self.assertEqual((default["status"], default["providerId"], default["confirmedAttempts"]),
                             ("matched", "deepseek-official", 2))
            example = run_report([mixed, mixed], (8, 2, 5), 1, "example")
            self.assertEqual((example["status"], example["confirmedAttempts"]), ("pending", 2))
            self.assertFalse(any(example["difference"].values()))
            self.assertEqual(example["pendingAttempts"],
                             [{"requestId": "example-wait", "attemptId": "c", "status": "missing_terminal"}])


class AttemptLogChecks(unittest.TestCase):
    def check_upstream_call(self, observed, sent, model, token, api="chat/completions", options=None, custom_headers=None):
        path, body, headers, upstream_request_id = observed
        self.assertEqual(path, NATIVE_PATHS.get(api, "/chat/completions"))
        expected_body = {**sent, "model": model}
        if api == "responses":
            expected_body["store"] = False
        self.assertEqual(body, expected_body)
        expected = {"content-type": "application/json",
                    "accept": "text/event-stream" if sent.get("stream") else "application/json"}
        if api == "messages":
            options = options or {}
            expected["x-api-key"] = token
            expected["anthropic-version"] = options.get("anthropic-version", "2023-06-01")
            if options.get("anthropic-beta"):
                expected["anthropic-beta"] = options["anthropic-beta"]
        else:
            expected["authorization"] = "Bearer " + token
        expected.update({name.lower(): value for name, value in (custom_headers or {}).items()})
        for name, value in expected.items():
            self.assertTrue(headers.get_all(name) == [value], f"incorrect or duplicate upstream header {name}")
        framing = "transfer-encoding" if headers.get("Transfer-Encoding") else "content-length"
        self.assertEqual({name.lower() for name in headers}, {*expected, "host", "accept-encoding", framing})
        self.assertIn("gzip", headers["Accept-Encoding"].lower())
        return upstream_request_id, headers

    def check_native_frame(self, api, original, actual, public_model):
        payload = json.loads(next(sse_data(io.BytesIO(original))))
        kind = payload.get("type")
        snapshot = None
        if api == "responses" and kind in ("response.created", "response.completed", "response.incomplete", "response.failed"):
            snapshot = payload.get("response")
        elif api == "messages" and kind == "message_start":
            snapshot = payload.get("message")
        if not isinstance(snapshot, dict) or "model" not in snapshot:
            self.assertTrue(actual == original, "an SSE event without a model field changed")
            return
        snapshot["model"] = public_model
        self.assertEqual([line for line in actual.splitlines() if line and not line.startswith(b"data:")],
                         [line for line in original.splitlines() if line and not line.startswith(b"data:")])
        self.assertTrue(json.loads(next(sse_data(io.BytesIO(actual)))) == payload,
                        "native SSE model or another payload field changed unexpectedly")

    def first_chat_frame(self, response, model=PUBLIC_MODEL):
        self.assertEqual(response.status, 200)
        self.assertEqual(response.headers.get_content_type(), "text/event-stream")
        request_id = response.headers.get("X-Request-Id", "").strip()
        self.assertTrue(request_id)
        first = json.loads(next(sse_data(response)))
        self.assertEqual(first["model"], model)
        self.assertEqual(first["choices"][0]["delta"]["content"], "first token")
        self.assertEqual(first["id"], UPSTREAM_ID)
        return request_id

    def protocol_records(self, event, request_id):
        return attempt_records(self.protocol_log.read_text(encoding="utf-8", errors="replace"), event, request_id)

    def wait_protocol_record(self, event, request_id, until, attempt_id=None):
        while True:
            matches = self.protocol_records(event, request_id)
            if attempt_id is not None:
                matches = [record for record in matches if record.partition(" ")[0] == attempt_id]
            if matches:
                self.assertEqual(len(matches), 1, f"duplicate {event} for {request_id}")
                return matches[0]
            remaining = until - time.monotonic()
            if remaining <= 0:
                self.fail(f"Protocol did not log {event} for {request_id} before the deadline")
            time.sleep(min(remaining, 0.04))

    def expect_usage(self, request_id, event, reason, usage, expected, *, upstream_id=UPSTREAM_ID,
                     endpoint="ds-flash", model=VENDOR_MODEL, provider="deepseek-official", attempt_id=None, until=None):
        self.assertTrue(request_id, "missing request ID on the HTTP response")
        record = self.wait_protocol_record(event, request_id, until if until is not None else time.monotonic() + 6,
                                           attempt_id)
        observed_attempt, _, facts = record.partition(" reason=")
        actual_reason, separator, fields = facts.partition(" reconciliation=")
        self.assertTrue(actual_reason and separator, f"invalid completion log for {request_id}")
        if reason is not None:
            self.assertEqual(actual_reason, reason)
        start = f"{observed_attempt} providerId={provider} endpointId={endpoint}"
        self.assertEqual(sum(line == start or line.startswith(start + " ")
                             for line in self.protocol_records("attempt_started", request_id)), 1)
        if attempt_id is not None:
            self.assertEqual(observed_attempt, attempt_id)
        # Decode the two JSON values independently. Their strings can contain spaces or ' usage='.
        account, end = json.JSONDecoder().raw_decode(fields)
        self.assertTrue(fields.startswith(" usage=", end), f"missing raw usage for {request_id}")
        self.assertEqual(json.loads(fields[end + len(" usage="):]), usage)
        self.assertEqual(account["providerResponseId"], upstream_id)
        self.assertEqual(account["providerId"], provider)
        self.assertEqual(account["model"], model)
        self.assertEqual(account["endpointId"], endpoint)
        for key in TOKEN_FIELDS:
            self.assertIn(type(account[key]), (int, type(None)), key)
        self.assertIsInstance(account["issues"], list)
        self.assertIsInstance(account["derived"], list)
        for key, value in expected.items():
            if key == "derived":
                self.assertCountEqual(account[key], value)
            else:
                self.assertEqual(account[key], value, key)
        if expected["status"] == "inconsistent":
            self.assertTrue(account["issues"], "inconsistent counts need a diagnostic")
        elif expected["status"] == "consistent":
            self.assertEqual(account["issues"], [])
        self.accounted_requests[request_id, observed_attempt] = event
        return observed_attempt


def wait_for_channels(test, gateway):
    from local_mode_smoke import wait_for
    from operations_checks import scrape

    # The next independent request must not race the mock Control's acknowledgement of the previous fault.
    wait_for(lambda: scrape(test, gateway),
             lambda m: m["zooway_gateway_channel_snapshot_available"] == 1 and m["zooway_gateway_channel_cooling"] == 0,
             "Gateway to finish reporting the fixture fault and receive a healthy view")


class ChatChainSmoke(AttemptLogChecks):
    def run(self, result=None):
        result = result or self.defaultTestResult()
        before = len(result.errors) + len(result.failures)
        super().run(result)
        if len(result.errors) + len(result.failures) > before:
            result.stop()  # Preserve the first failure on the class-wide Gateway and Protocol.
        return result

    @classmethod
    def setUpClass(cls):
        stack = ExitStack()
        cls.addClassCleanup(stack.close)
        if results := os.getenv("CHAT_CHAIN_RESULTS_DIR"):
            Path(results).mkdir(parents=True, exist_ok=True)
            directory = tempfile.mkdtemp(dir=results)
            print("Chat-chain evidence:", directory, flush=True)
        else:
            directory = stack.enter_context(tempfile.TemporaryDirectory())
        cls.gateway_log = Path(directory) / "gateway.log"
        cls.protocol_log = Path(directory) / "protocol.log"
        cls.upstream = stack.enter_context(fake_deepseek())
        cls.fake_key = "offline-" + secrets.token_hex(16)
        cls.metrics_token = secrets.token_urlsafe(24)
        cls.private_markers = {cls.fake_key, "client-only-test-token", "client-only-test-cookie", "client-only-native-key"}
        cls.detached_requests = {}
        cls.accounted_requests = {}
        cls.gateway_traces = {}
        # Run after both JVMs stop, before the temporary logs are removed.
        stack.callback(cls.check_stopped_services)
        cls.primary_endpoint = {
            "id": "ds-flash", "protocol": "openai-chat", "providerId": "deepseek-official", "usage-format": "deepseek", "model": VENDOR_MODEL,
            "base-url": f"http://{HOST}:{cls.upstream.server_port}", "api-key-env": "DEEPSEEK_API_KEY",
        }
        cls.protocol_env = {"DEEPSEEK_BASE_URL": cls.primary_endpoint["base-url"] + "/",
                            "DEEPSEEK_MODEL": VENDOR_MODEL, "DEEPSEEK_API_KEY": cls.fake_key,
                            "LOGGING_LEVEL_ORG_ZOOWAY_PROTOCOL_LLM": "DEBUG",
                            "LOGGING_LEVEL_ORG_ZOOWAY_PROTOCOL_HTTP": "DEBUG"}
        cls.protocol = stack.enter_context(service("protocol", cls.protocol_env, directory))
        cls.gateway = stack.enter_context(service("gateway", {
            "GATEWAY_PROTOCOL_MODE": "remote",
            "LOGGING_LEVEL_ORG_ZOOWAY_GATEWAY_OBSERVABILITY": "DEBUG",
            "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{cls.protocol}",
            "GATEWAY_CHAT_MODEL": PUBLIC_MODEL,
            "ZOOWAY_METRICS_TOKEN": cls.metrics_token,
            "GATEWAY_REQUEST_TIMEOUT": f"{GATEWAY_TEST_TIMEOUT}s",
        }, directory))
        from accounts_smoke import wait_for_model_key
        key = fixture_headers(cls.gateway)["Authorization"].removeprefix("Bearer ")
        wait_for_model_key(cls.gateway, key, (PUBLIC_MODEL,))

    def setUp(self):
        wait_for_channels(self, self.gateway)
        self.upstream.calls = queue.Queue()
        self.upstream.content_types.clear()
        self.upstream.json_reply = None
        self.upstream.unfinished_json = None
        self.upstream.native_stream = None
        self.stream = StreamGate()
        self.upstream.stream = self.stream
        self.addCleanup(self.stream.allow_usage.set)

    def chat(self, body):
        return post(self.gateway, "/gateway/v1/chat/completions", body, {
            "Cookie": "session=client-only-test-cookie",
            "anthropic-version": "2023-01-01",
            "anthropic-beta": "fixture-for-messages", **CALLER_CONTEXT,
        })

    def check_upstream(self, sent):
        observation = self.check_upstream_call(self.upstream.calls.get(timeout=1), sent, VENDOR_MODEL, self.fake_key)
        self.assertTrue(self.upstream.calls.empty(), "more than one upstream request")
        return observation

    def private_stream(self, model):
        prompt = "private-smoke-prompt-" + secrets.token_hex(12)
        self.private_markers.add(prompt)
        return {"model": model, "messages": [{"role": "user", "content": prompt}], "stream": True}

    def native_post(self, api, body, options=None):
        headers = {"Cookie": "session=client-only-test-cookie", **CALLER_CONTEXT, **(options or {})}
        return post(self.gateway, f"/gateway/v1/{api}", body, headers)

    def native_request_id(self, response):
        ids = response.headers.get_all("X-Request-Id") or []
        self.assertEqual(len(ids), 1)
        self.assertTrue(ids[0].strip() and ids[0] != CALLER_CONTEXT["X-Request-Id"])
        self.assertIsNone(response.headers.get("X-Attempt-Id"))
        return ids[0]

    def check_native_upstream(self, api, sent, options=None):
        observation = self.check_upstream_call(self.upstream.calls.get(timeout=1), sent, VENDOR_MODEL, self.fake_key,
                                               api, options)
        self.assertTrue(self.upstream.calls.empty(), "duplicate native upstream request")
        return observation

    def test_native_json_and_http_errors(self):
        options = {"anthropic-version": "2023-01-01", "anthropic-beta": "fixture-a,fixture-b"}
        errors = {"responses": {"error": {"code": "rate_limit_exceeded", "message": "fixture limit"}},
                  "messages": {"type": "error", "error": {"type": "rate_limit_error", "message": "fixture limit"}}}
        content_type = "application/json; charset=UTF-8"
        self.upstream.content_types["application/json"] = content_type
        outcomes = (
            (200, False, 200, "complete"),
            (429, True, 429, "http_error"),
            (200, True, 502, "upstream_error"),
        )
        for api, (status, upstream_error, expected_status, reason) in product(NATIVE_PATHS, outcomes):
            with self.subTest(api=api, status=status, error=upstream_error):
                request = native_request(api, "preserve native request")
                payload = errors[api] if upstream_error else native_reply(api)
                if upstream_error and status == 200:
                    payload = {**payload, "id": NATIVE_IDS[api], "usage": NATIVE_USAGE[api]}
                raw = ("  " + json.dumps(payload, ensure_ascii=False, indent=1) + "\n").encode()
                if api == "responses" and not upstream_error:
                    score = "0.12345678901234567890123456789"
                    raw = raw.replace(b"{", b'{"vendor_extension":{"score":' + score.encode("ascii") + b'},', 1)
                    payload["vendor_extension"] = {"score": Decimal(score)}
                self.upstream.json_reply = (status, raw)
                with self.native_post(api, request, options) as response:
                    self.assertEqual(response.status, expected_status)
                    self.assertEqual(response.headers.get_all("Content-Type"), [content_type])
                    if upstream_error:
                        self.assertEqual(response.read(), raw)
                    else:
                        self.assertEqual(json.load(response, parse_float=Decimal), {**payload, "model": PUBLIC_MODEL})
                    request_id = self.native_request_id(response)
                    if api == "messages":
                        self.assertEqual(response.headers.get("request-id"), request_id)
                upstream_http_id, _ = self.check_native_upstream(api, request, options)
                endpoint = "ds-flash"
                attempt_id = self.expect_usage(
                    request_id, "json_attempt_usage", reason, payload.get("usage"),
                    NATIVE_ACCOUNT[api] if "usage" in payload else UNKNOWN_ACCOUNT,
                    upstream_id=payload.get("id"), endpoint=endpoint,
                )
                self.gateway_traces[request_id, attempt_id] = api, endpoint, status, upstream_http_id
                if status == 429:
                    wait_for_channels(self, self.gateway)

    def read_native_stream(self, api, terminal, *, detach=False):
        marker = "native-stream-" + secrets.token_hex(12)
        self.private_markers.add(marker)
        request = native_request(api, marker, stream=True)
        first, tail = native_frames(api, terminal)
        self.upstream.native_stream = first, tail
        content_type = "text/event-stream; charset=UTF-8"
        self.upstream.content_types["text/event-stream"] = content_type
        self.stream.allow_usage.clear()
        attempt = None
        try:
            with self.native_post(api, request) as response:
                self.assertEqual(response.status, 200)
                self.assertEqual(response.headers.get_all("Content-Type"), [content_type])
                request_id = self.native_request_id(response)
                # Without an immediate flush the terminal event will never be released by this test.
                self.check_native_frame(api, first, read_sse_frame(response), PUBLIC_MODEL)
                if not detach:
                    self.stream.allow_usage.set()
                    self.check_native_tail(api, response, tail)
            if detach:
                attempt = self.wait_protocol_record("sse_downstream_detached", request_id, time.monotonic() + 5)
                self.assertFalse(self.protocol_records("sse_attempt_usage", request_id))
                self.detached_requests[request_id] = request["messages" if api == "messages" else "input"]
        finally:
            self.stream.allow_usage.set()
        self.check_native_upstream(api, request)
        return request_id, attempt

    def check_native_tail(self, api, response, tail):
        for expected in tail:
            actual = read_sse_frame(response)
            while actual == HEARTBEAT:
                actual = read_sse_frame(response)
            self.check_native_frame(api, expected, actual, PUBLIC_MODEL)
        self.assertEqual(response.read().replace(HEARTBEAT, b""), b"")

    def test_native_sse_completion_and_disconnect(self):
        for api, terminal in (("responses", "response.completed"), ("messages", "message_stop")):
            for detach in (False, True):
                with self.subTest(api=api, detached=detach):
                    request_id, attempt_id = self.read_native_stream(api, terminal, detach=detach)
                    self.expect_usage(request_id, "sse_attempt_usage", "done", NATIVE_USAGE[api],
                                      {**NATIVE_ACCOUNT[api], **PUBLIC_PROVENANCE},
                                      upstream_id=NATIVE_IDS[api], endpoint="ds-flash", attempt_id=attempt_id)

    def test_native_sse_failure_and_partial_usage(self):
        for api, terminal, reason in (("responses", "response.incomplete", "incomplete"),
                                      ("responses", "response.failed", "upstream_error"), ("responses", "error", "upstream_error"),
                                      ("messages", "error", "upstream_error"), ("messages", "eof", "eof")):
            with self.subTest(api=api, terminal=terminal):
                request_id, _ = self.read_native_stream(api, terminal)
                if api == "messages":
                    # The start event's output is provisional even when every cache count is present.
                    usage = {**NATIVE_USAGE[api], "output_tokens": 1}
                    account = {"status": "incomplete", "inputTokens": 24, "cacheWriteTokens": 3}
                elif terminal == "response.incomplete":
                    usage, account = NATIVE_USAGE[api], NATIVE_ACCOUNT[api]
                else:
                    usage, account = None, UNKNOWN_ACCOUNT
                self.expect_usage(request_id, "sse_attempt_usage", reason, usage, account,
                                  upstream_id=NATIVE_IDS[api], endpoint="ds-flash")

        error = {**ERROR_RESPONSE, "id": UPSTREAM_ID, "model": VENDOR_MODEL, "usage": STREAM_USAGE}
        frame = b"data: " + json.dumps(error, ensure_ascii=False).encode() + b"\r\n\r\n"
        self.upstream.native_stream = frame, []  # Upstream closes immediately after its error, without [DONE].
        self.stream.allow_usage.set()
        request = {"model": PUBLIC_MODEL, "stream": True, "messages": ERROR_MESSAGE}
        with self.chat(request) as response:
            self.assertEqual(response.status, 200)
            self.assertEqual(response.read(), frame)
            request_id = response.headers["X-Request-Id"]
        self.check_upstream(request)
        self.expect_usage(request_id, "sse_attempt_usage", "upstream_error", STREAM_USAGE,
                          {**FULL_ACCOUNT, **PUBLIC_PROVENANCE})

    def test_public_sse_rejects_unreadable_model_before_first_event(self):
        api = "messages"
        model = "private-model-on-upstream"
        long_message = {"padding": "x" * (256 * 1024), "model": model}
        start = sse_frame("message_start", message=long_message)
        conflicting = sse_frame("message_start", message={"model": model}).replace(
            b"event: message_start", b"event: content_block_delta", 1,
        )
        cases = ((b"event: message_start\r\ndata: {\"model\":\"" + model.encode() + b"\"\r\n\r\n", "upstream_error"),
                 (conflicting, "upstream_error"), (start, None))
        self.stream.allow_usage.set()
        for index, (first, reason) in enumerate(cases):
            with self.subTest(case=index):
                self.upstream.native_stream = first, []
                request = native_request(api, "invalid first snapshot", stream=True)
                with self.native_post(api, request) as response:
                    self.assertEqual(response.status, 502)
                    self.assertNotIn(model.encode(), response.read())
                    request_id = self.native_request_id(response)
                self.check_native_upstream(api, request)
                self.expect_usage(request_id, "sse_attempt_usage", reason, None, UNKNOWN_ACCOUNT,
                                  upstream_id=None, endpoint="ds-flash")

    def test_known_text_delta_keeps_event_and_text(self):
        first, tail = native_frames("messages", "message_stop")
        text = ('"model":"' + VENDOR_MODEL + '" ') * 6000
        delta = b"id: text-2\r\n" + sse_frame("content_block_delta", index=0, delta={"type": "text_delta", "text": text})
        self.assertLess(len(delta), 256 * 1024)
        self.upstream.native_stream = first, [delta, *tail]
        self.stream.allow_usage.set()
        request = native_request("messages", "large literal delta", stream=True)
        with self.native_post("messages", request) as response:
            self.assertEqual(response.status, 200)
            request_id = self.native_request_id(response)
            self.check_native_frame("messages", first, read_sse_frame(response), PUBLIC_MODEL)
            self.assertTrue(read_sse_frame(response) == delta, "large provider text or event metadata was changed")
            self.assertTrue(response.read() == b"".join(tail), "events after the large text delta changed")
        self.check_native_upstream("messages", request)
        self.expect_usage(request_id, "sse_attempt_usage", "done", NATIVE_USAGE["messages"],
                          {**NATIVE_ACCOUNT["messages"], **PUBLIC_PROVENANCE}, upstream_id=NATIVE_IDS["messages"],
                          endpoint="ds-flash")

    def test_oversize_sse_event_for_attached_detached_and_legacy_readers(self):
        first, tail = native_frames("messages", "message_stop")
        marker = "oversized-text-event"
        delta = sse_frame("content_block_delta", delta={"type": "text_delta", "text": marker + "p" * (256 * 1024)})
        self.upstream.native_stream = first, [delta, *tail]
        request = native_request("messages", "size after first event", stream=True)
        with self.native_post("messages", request) as response:
            self.assertEqual(response.status, 200)
            request_id = self.native_request_id(response)
            self.check_native_frame("messages", first, read_sse_frame(response), PUBLIC_MODEL)
            self.stream.allow_usage.set()
            remaining = bytearray()
            try:
                while chunk := response.read1(65536):
                    remaining.extend(chunk)
            except http.client.IncompleteRead as error:
                remaining.extend(error.partial)
            except ConnectionError:
                pass  # A committed HTTP/1.1 stream can end with a socket reset.
            self.assertNotIn(marker.encode(), remaining)
            self.assertNotIn(b"message_stop", remaining)
        self.check_native_upstream("messages", request)
        self.expect_usage(request_id, "sse_attempt_usage", None, {**NATIVE_USAGE["messages"], "output_tokens": 1},
                          {"status": "incomplete", "publicModel": PUBLIC_MODEL}, upstream_id=NATIVE_IDS["messages"],
                          endpoint="ds-flash")
        # An older internal consumer supplied no public model and still receives the vendor wire bytes.
        with post_endpoint(self.protocol, "ds-flash", request, "legacy-large-delta",
                             path="/internal/messages") as response:
            self.assertEqual(response.status, 200)
            self.assertTrue(response.read() == b"".join([first, delta, *tail]), "legacy SSE passthrough changed")
        self.check_native_upstream("messages", request)

        # This time detach the public client before the oversized event reaches Protocol.
        self.stream.allow_usage.clear()
        marker = "detach-before-large-delta-" + secrets.token_hex(10)
        self.private_markers.add(marker)
        request = native_request("messages", marker, stream=True)
        with self.native_post("messages", request) as response:
            self.assertEqual(response.status, 200)
            request_id = self.native_request_id(response)
            self.check_native_frame("messages", first, read_sse_frame(response), PUBLIC_MODEL)
        attempt = self.wait_protocol_record("sse_downstream_detached", request_id, time.monotonic() + 6)
        self.assertFalse(self.protocol_records("sse_attempt_usage", request_id))
        self.stream.allow_usage.set()
        self.expect_usage(request_id, "sse_attempt_usage", "done", NATIVE_USAGE["messages"],
                          {**NATIVE_ACCOUNT["messages"], **PUBLIC_PROVENANCE}, upstream_id=NATIVE_IDS["messages"],
                          endpoint="ds-flash", attempt_id=attempt)
        self.check_native_upstream("messages", request)
        self.detached_requests[request_id] = request["messages"]

    def test_endpoint_protocol_restrictions(self):
        chat = {**self.primary_endpoint, "id": "only-chat"}
        messages = {**chat, "id": "only-messages", "protocol": "anthropic-messages", "usage-format": "anthropic-messages"}
        config = {**self.protocol_env, "SPRING_APPLICATION_JSON": json.dumps({"protocol": endpoint_catalog(chat, messages)})}
        with tempfile.TemporaryDirectory() as work, service("protocol", config, work) as protocol:
            for api, wrong in (("responses", "only-chat"), ("messages", "only-chat"), ("chat/completions", "only-messages")):
                with self.subTest(api=api):
                    request_id = "wrong-protocol-" + api.replace("/", "-")
                    request = native_request("responses" if api == "responses" else "messages", "wrong endpoint")
                    with post_endpoint(protocol, wrong, request, request_id, path=f"/internal/{api}") as response:
                        self.assertEqual(response.status, 400)
                        error = json.load(response)
                    self.assertTrue(error["error"]["message"])
                    if api == "messages":
                        self.assertEqual(error["type"], "error")
                    self.assertTrue(self.upstream.calls.empty(), "incompatible endpoint called an upstream")
        for api in NATIVE_PATHS:
            with self.subTest(unknown_model=api):
                request = {**native_request(api, "unknown model"), "model": "not-configured"}
                with self.native_post(api, request) as response:
                    self.assertEqual(response.status, 403)
                    request_id = self.native_request_id(response)
                    error = json.load(response)
                    self.assertTrue(error["error"]["message"])
                    if api == "messages":
                        self.assertEqual((error["type"], error["request_id"]), ("error", request_id))
                self.assertFalse(self.protocol_records("attempt_started", request_id))
                self.assertTrue(self.upstream.calls.empty(), "unknown public model called an upstream")

    def test_native_request_shapes_before_upstream_dispatch(self):
        requests = {"chat/completions": {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": "chat"}]},
                    "responses": native_request("responses", "response"), "messages": native_request("messages", "message")}
        for api, invalid in (("chat/completions", {"messages": []}), ("chat/completions", {"stream": "true"}),
                             ("messages", {"messages": [{"role": 9}]}), ("messages", {"max_tokens": -1}),
                             ("responses", {"input": 9}), ("responses", {"input": ["text"]}),
                             ("chat/completions", {"max_tokens": -1}), ("chat/completions", {"max_completion_tokens": 0}),
                             ("responses", {"max_output_tokens": "12"}), ("responses", {"previous_response_id": "resp-previous"}),
                             ("messages", {"max_tokens": 2.5})):
            with self.subTest(api=api, invalid=invalid):
                with self.native_post(api, {**requests[api], **invalid}) as response:
                    self.assertEqual(response.status, 400)
                    request_id = response.headers["X-Request-Id"]
                    self.assertTrue(json.load(response)["error"]["message"])
                finished = self.wait_protocol_record("Protocol response finished", request_id, time.monotonic() + 3)
                self.assertIn("status=400", finished)
                self.assertTrue(self.upstream.calls.empty(), "invalid native request reached the provider")
        for api, request in (("messages", {**requests["messages"], "max_tokens": 0}),
                             ("messages", {k: v for k, v in requests["messages"].items() if k != "max_tokens"}),
                             ("responses", {"model": PUBLIC_MODEL, "input": "complete turn", "store": True})):
            with self.subTest(api=api, keys=list(request)):
                self.upstream.json_reply = 200, native_reply(api)
                with self.native_post(api, request) as response:
                    self.assertEqual(response.status, 200)
                    self.assertEqual(json.load(response)["model"], PUBLIC_MODEL)
                self.check_native_upstream(api, request)

    def test_disconnected_sse_collects_usage(self):
        request = self.private_stream(PUBLIC_MODEL)
        with self.chat(request) as stream_response:
            request_id = self.first_chat_frame(stream_response)
            stream_http_id, stream_headers = self.check_upstream(request)
            # Complete another Gateway route while the first SSE is still open in both services.
            ordinary = native_request("messages", "overlapping JSON request")
            reply = native_reply("messages")
            self.upstream.json_reply = 200, reply
            with self.native_post("messages", ordinary) as response:
                self.assertEqual(response.status, 200)
                json_request_id = self.native_request_id(response)
                self.assertEqual(json.load(response), {**reply, "model": PUBLIC_MODEL})
            json_http_id, json_headers = self.check_native_upstream("messages", ordinary)
        attempt_id = self.wait_protocol_record("sse_downstream_detached", request_id, time.monotonic() + 8)
        self.assertTrue(attempt_id)
        self.assertFalse(self.protocol_records("sse_attempt_usage", request_id))
        self.stream.allow_usage.set()
        self.expect_usage(request_id, "sse_attempt_usage", "done", STREAM_USAGE, {**FULL_ACCOUNT, **PUBLIC_PROVENANCE},
                          attempt_id=attempt_id)
        json_attempt = self.expect_usage(json_request_id, "json_attempt_usage", "complete", NATIVE_USAGE["messages"],
                                         NATIVE_ACCOUNT["messages"], upstream_id=reply["id"], endpoint="ds-flash")
        internal = {request_id, attempt_id, json_request_id, json_attempt}
        self.assertEqual(len(internal | {stream_http_id, json_http_id, UPSTREAM_ID, reply["id"]}), 8,
                         "internal IDs, provider HTTP IDs, and generated object IDs must be distinct")
        self.assertTrue(internal.isdisjoint(CALLER_CONTEXT.values()), "an inbound ID was reused")
        for headers in (stream_headers, json_headers):
            self.assertFalse(any(identifier in value for value in headers.values() for identifier in internal),
                             "an internal ID reached the provider under another header")
        self.gateway_traces[request_id, attempt_id] = "chat/completions", "ds-flash", 200, stream_http_id
        self.gateway_traces[json_request_id, json_attempt] = "messages", "ds-flash", 200, json_http_id
        self.detached_requests[request_id] = request["messages"]

    def test_disconnected_sse_stops_at_original_deadline(self):
        request = self.private_stream("ds-flash")
        request_id = "short-" + secrets.token_hex(12)
        attempt_id = "try-" + secrets.token_hex(12)
        # Spend half the budget before the first event. Restarting the original budget
        # at disconnect would now miss our assertion window by more than one second.
        self.stream.allow_first.clear()
        release_first = threading.Timer(2.5, self.stream.allow_first.set)
        self.addCleanup(release_first.cancel)
        expires = time.monotonic() + 5
        headers = {"X-Request-Id": request_id, "X-Attempt-Id": attempt_id,
                   "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 5000), "X-Gateway-Endpoint-Id": "ds-flash"}
        release_first.start()
        call = post(self.protocol, "/internal/chat/completions", request, headers)
        with call as response:
            self.assertEqual(self.first_chat_frame(response, VENDOR_MODEL), request_id)
        self.assertEqual(self.wait_protocol_record("sse_downstream_detached", request_id, expires), attempt_id)
        count_at_detach = self.stream.heartbeats
        # The upstream continues sending heartbeats without ever releasing usage.
        self.expect_usage(request_id, "sse_attempt_usage", "deadline", None,
                          {**UNKNOWN_ACCOUNT, "publicModel": None, "reportedModel": VENDOR_MODEL},
                          attempt_id=attempt_id, until=expires + 1)
        self.assertGreaterEqual(time.monotonic(), expires - 0.08, "Protocol stopped before the original deadline")
        self.assertGreater(self.stream.heartbeats, count_at_detach, "the upstream sent no heartbeat after detach")
        self.assertTrue(self.stream.peer_closed.wait(timeout=2), "Protocol left the upstream socket open")
        self.check_upstream(request)
        self.detached_requests[request_id] = request["messages"]

    def test_json(self):
        request = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": "你好"}],
                   "temperature": 0.37, "max_tokens": 42, "response_format": {"type": "json_object"}}
        with patch.dict(self.upstream.request_id_headers, {"/chat/completions": None}), self.chat(request) as response:
            self.assertEqual(response.status, 200)
            request_id = response.headers.get("X-Request-Id", "").strip()
            self.assertTrue(request_id)
            self.assertEqual(response.headers.get("Content-Encoding", "identity").lower(), "identity")
            result = json.load(response)
            self.assertEqual(result["model"], PUBLIC_MODEL)
            self.assertEqual(result["choices"][0]["message"]["content"], "hello")
            self.assertEqual(result["usage"], USAGE)
        self.check_upstream(request)
        attempt_id = self.expect_usage(request_id, "json_attempt_usage", "complete", USAGE,
                                       {**FULL_ACCOUNT, **PUBLIC_PROVENANCE})
        self.gateway_traces[request_id, attempt_id] = "chat/completions", "ds-flash", 200, "null"

    def test_json_response_content_type(self):
        reply = {"id": UPSTREAM_ID, "usage": USAGE}
        cases = ((False, 200, None), (False, 200, "application/vnd.test+json; charset=UTF-8"), (True, 429, None))
        for stream, status, content_type in cases:
            with self.subTest(stream=stream, status=status, content_type=content_type):
                self.upstream.content_types["application/json"] = content_type
                self.upstream.json_reply = (status, reply)
                request = {"model": PUBLIC_MODEL, "stream": stream, "messages": [{"role": "user", "content": "hello"}]}
                with self.chat(request) as response:
                    self.assertEqual(response.status, status)
                    self.assertEqual(response.headers.get_all("Content-Type"), [content_type or "application/json"])
                    self.assertEqual(json.load(response), reply)
                self.check_upstream(request)

    def test_unfinished_json_expires_without_usage(self):
        # Both billing fields are present before the stalled part of the upstream response.
        fields = (json.dumps({"id": UPSTREAM_ID, "usage": USAGE})[:-1] + ',"choices":[').encode()
        for public in (False, True):
            with self.subTest(public=public):
                peer_closed = threading.Event()
                self.upstream.unfinished_json = (fields + b" " * (128 * 1024), peer_closed)
                request = {"model": PUBLIC_MODEL if public else "ds-flash",
                           "messages": [{"role": "user", "content": "unfinished JSON"}]}
                expires = time.monotonic() + (GATEWAY_TEST_TIMEOUT if public else 2)
                headers = {"X-Request-Id": "partial-" + secrets.token_hex(8), "X-Attempt-Id": "partial-attempt",
                           "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 2000), "X-Gateway-Endpoint-Id": "ds-flash"}
                call = self.chat(request) if public else post(self.protocol, "/internal/chat/completions", request, headers)
                with call as response:
                    self.assertEqual(response.status, 504)
                    self.assertNotIn(UPSTREAM_ID.encode(), response.read(), "partial upstream body escaped")
                    request_id = response.headers["X-Request-Id"]
                self.assertGreaterEqual(time.monotonic(), expires - 0.1, "ended before the original deadline")
                self.assertTrue(peer_closed.wait(timeout=2), "Protocol left the unfinished upstream response open")
                self.check_upstream(request)
                if not public:
                    # Supplying the deadline directly makes Protocol its sole enforcer.
                    self.expect_usage(request_id, "json_attempt_usage", "deadline", None, UNKNOWN_ACCOUNT,
                                      upstream_id=None, attempt_id=headers["X-Attempt-Id"])

    def test_non_stream_response_size_after_decompression(self):
        limit = 8 * 1024 * 1024
        prefix = (json.dumps({"id": UPSTREAM_ID, "usage": USAGE})[:-1] + ',\r\n "choices":[{"message":{"content":"').encode()
        suffix = b'","role":"assistant"},"index":0}]}\r\n'
        request = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": "response size"}]}
        for size, status in ((limit, 200), (limit + 1, 502)):
            with self.subTest(decoded_bytes=size):
                body = prefix + b"x" * (size - len(prefix) - len(suffix)) + suffix
                self.upstream.json_reply = (200, body)  # Sent as gzip with a much smaller wire Content-Length.
                with self.chat(request) as response:
                    self.assertEqual(response.status, status)
                    request_id = response.headers["X-Request-Id"]
                    received = response.read()
                self.check_upstream(request)
                if status == 200:
                    self.assertTrue(received == body, "the exact-limit response bytes changed")
                    self.expect_usage(request_id, "json_attempt_usage", "complete", USAGE, FULL_ACCOUNT)
                else:
                    self.assertNotIn(UPSTREAM_ID.encode(), received, "oversized upstream prefix escaped")
                    self.expect_usage(request_id, "json_attempt_usage", "response_too_large", None,
                                      UNKNOWN_ACCOUNT, upstream_id=None)

    def test_configured_small_limit_only_applies_to_non_stream_responses(self):
        config = {**self.protocol_env, "PROTOCOL_MAX_NON_STREAM_RESPONSE_SIZE": "128B"}
        with tempfile.TemporaryDirectory() as tmp, service("protocol", config, tmp) as limited:
            request = {"model": "ds-flash", "messages": [{"role": "user", "content": "small limit"}]}
            headers = {"X-Request-Id": "small-limit", "X-Attempt-Id": "json",
                       "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 10000), "X-Gateway-Endpoint-Id": "ds-flash"}
            with post(limited, "/internal/chat/completions", request, headers) as response:
                self.assertEqual(response.status, 502)
                self.assertNotIn(UPSTREAM_ID.encode(), response.read())
            self.check_upstream(request)
            request = {**request, "stream": True}
            headers["X-Attempt-Id"] = "sse"
            with post(limited, "/internal/chat/completions", request, headers) as response:
                self.assertEqual(response.status, 200)
                frames = sse_data(response)
                first = next(frames)
                self.assertGreater(len(first.encode()), 128)
                self.assertEqual(json.loads(first)["choices"][0]["delta"]["content"], "first token")
                self.stream.allow_usage.set()
                self.assertEqual(json.loads(next(frames))["usage"], STREAM_USAGE)
                self.assertEqual(list(frames), ["[DONE]"])
            self.check_upstream(request)

    def test_invalid_public_json_and_legacy_internal_response(self):
        invalid = json.dumps({"id": UPSTREAM_ID, "model": VENDOR_MODEL, "usage": USAGE}).encode() + b'\r\n {"another":"root"}\n'
        request = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": "raw upstream bytes"}]}
        for public, status, raw, expected_status, reason in (
                (True, 200, invalid, 502, "upstream_error"), (False, 200, invalid, 200, "complete"),
                (True, 429, b"  vendor error\r\n", 429, "http_error")):
            with self.subTest(public=public, status=status):
                self.upstream.json_reply = (status, raw)
                call = self.chat(request) if public else post_endpoint(
                    self.protocol, "ds-flash", request, "legacy-invalid-json",
                )
                with call as response:
                    self.assertEqual(response.status, expected_status)
                    body = response.read()
                    if expected_status == 502:
                        self.assertNotIn(VENDOR_MODEL.encode(), body)
                        self.assertNotIn(UPSTREAM_ID.encode(), body)
                    else:
                        self.assertEqual(body, raw)
                    request_id = response.headers["X-Request-Id"]
                self.check_upstream(request)
                self.expect_usage(request_id, "json_attempt_usage", reason, None, UNKNOWN_ACCOUNT, upstream_id=None)

    def read_incremental_sse(self, request, status, content_type="text/event-stream"):
        self.stream.allow_usage.clear()
        try:
            with self.chat(request) as response:
                self.assertEqual(response.status, status)
                self.assertEqual(response.headers.get_all("Content-Type"), [content_type])
                request_id = response.headers["X-Request-Id"]
                self.assertTrue(request_id)
                frames = sse_data(response)
                first = json.loads(next(frames))
                self.assertEqual(first["choices"][0]["delta"]["content"], "first token")
                self.stream.allow_usage.set()
                last = json.loads(next(frames))
                self.assertEqual(last["usage"], STREAM_USAGE)
                if status == 200:
                    self.assertEqual((first["model"], last["model"]), (PUBLIC_MODEL, PUBLIC_MODEL))
                self.assertEqual(list(frames), ["[DONE]"])
        except TimeoutError as exc:
            self.fail(f"Gateway did not deliver the SSE frames before the socket deadline: {exc}")
        finally:
            self.stream.allow_usage.set()
        self.check_upstream(request)
        return request_id

    def test_incremental_sse(self):
        request = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": "stream"}],
                   "stream": True, "stream_options": {"include_usage": True}}
        for content_type in (None, "text/event-stream; charset=UTF-8"):
            with self.subTest(content_type=content_type):
                self.upstream.content_types["text/event-stream"] = content_type
                request_id = self.read_incremental_sse(request, 200, content_type or "text/event-stream")
                self.expect_usage(request_id, "sse_attempt_usage", "done", STREAM_USAGE, FULL_ACCOUNT)

    def test_upstream_sse_for_non_stream_request(self):
        request = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": "unexpected SSE"}],
                   "stream": False}
        self.stream.force_sse_status = 200
        self.stream.allow_first.clear()
        try:
            with self.chat(request) as response:
                self.assertEqual(response.status, 502)
                self.assertEqual(response.headers.get_content_type(), "application/json")
                self.assertIsNone(response.headers.get("X-Gateway-Failover"))
                self.assertEqual(json.load(response)["error"]["type"], "upstream_error")
                request_id = response.headers["X-Request-Id"]
        finally:
            self.stream.allow_first.set()
        self.check_upstream(request)
        self.assertTrue(self.stream.peer_closed.wait(2), "Protocol kept reading the unexpected stream")
        self.expect_usage(request_id, "json_attempt_usage", "unexpected_event_stream", None, UNKNOWN_ACCOUNT, upstream_id=None)

        self.stream.force_sse_status = 429
        request_id = self.read_incremental_sse(request, 429)
        self.expect_usage(request_id, "json_attempt_usage", "http_error", STREAM_USAGE, FULL_ACCOUNT)

    def test_upstream_status(self):
        request = {"model": PUBLIC_MODEL, "messages": ERROR_MESSAGE}
        with self.chat(request) as response:
            self.assertEqual(response.status, 429)
            request_id = response.headers["X-Request-Id"]
            self.assertEqual(json.load(response), ERROR_RESPONSE)
        upstream_http_id, _ = self.check_upstream(request)
        attempt_id = self.expect_usage(request_id, "json_attempt_usage", "http_error", None, UNKNOWN_ACCOUNT,
                                       upstream_id=None)
        self.gateway_traces[request_id, attempt_id] = "chat/completions", "ds-flash", 429, upstream_http_id

    def test_generated_upstream_transport_errors(self):
        request = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": "transport failure"}]}
        for fault in ("closed_before_headers", "invalid_content_type"):
            with self.subTest(fault=fault):
                sent = {**request, "fixture_drop_connection": fault == "closed_before_headers"}
                if fault == "invalid_content_type":
                    self.upstream.content_types["application/json"] = "invalid media type"
                with self.chat(sent) as response:
                    self.assertEqual(response.status, 502)
                    request_id = response.headers["X-Request-Id"]
                    self.assertEqual(json.load(response)["error"]["type"], "upstream_error")
                self.check_upstream(sent)
                self.expect_usage(request_id, "json_attempt_usage", "upstream_error", None, UNKNOWN_ACCOUNT, upstream_id=None)

    def test_stream_request_with_metered_json_error(self):
        reply = {**ERROR_RESPONSE, "id": "failed-but-metered", "usage": USAGE}
        self.upstream.json_reply = (429, reply)
        request = {"model": PUBLIC_MODEL, "stream": True, "messages": ERROR_MESSAGE}
        with self.chat(request) as response:
            self.assertEqual(response.status, 429)
            self.assertEqual(response.headers.get_content_type(), "application/json")
            request_id = response.headers["X-Request-Id"]
            self.assertEqual(json.load(response), reply)
        self.check_upstream(request)
        self.expect_usage(request_id, "sse_attempt_usage", "http_error", USAGE, FULL_ACCOUNT,
                          upstream_id=reply["id"])

    def test_json_cache_accounting_edges(self):
        totals = {"prompt_tokens": 100, "completion_tokens": 12, "total_tokens": 112}
        cases = [
            ("zero-hit-alias", {**totals, "prompt_tokens_details": {"cached_tokens": 0}},
             {**FULL_ACCOUNT, "cacheHitTokens": 0, "cacheMissTokens": 100, "derived": ["cacheMissTokens"]}),
            ("unreported-cache", totals,
             {**FULL_ACCOUNT, "status": "incomplete", "cacheHitTokens": None, "cacheMissTokens": None}),
            ("disagreeing-alias", {**USAGE, "prompt_tokens_details": {"cached_tokens": 79}},
             {"status": "inconsistent"}),
            ("wrong-total", {**USAGE, "total_tokens": 113}, {"status": "inconsistent"}),
            ("no-top-level-usage", None, UNKNOWN_ACCOUNT),
        ]
        answer_marker = "private-long-answer-" + secrets.token_hex(12)
        self.private_markers.add(answer_marker)
        for name, raw, expected in cases:
            with self.subTest(case=name):
                request = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": name}]}
                # Put a large choice and misleading nested fields before the real top-level id and usage.
                content = (answer_marker + " ") * 30000 if name == "zero-hit-alias" else f'model="{VENDOR_MODEL}"'
                message = {"role": "assistant", "content": content, "model": VENDOR_MODEL, "id": "nested",
                           "usage": {"total_tokens": 999}}
                reply = {"object": "chat.completion", "choices": [{"index": 0, "message": message}],
                         "id": "chatcmpl-" + name, "model": VENDOR_MODEL}
                if name == "disagreeing-alias":
                    reply["model"] = {"revision": "unusable-provider-tag"}
                    expected = {**expected, "reportedModel": None}
                if raw is not None:
                    reply["usage"] = raw
                self.upstream.json_reply = (200, reply)
                with self.chat(request) as response:
                    self.assertEqual(response.status, 200)
                    request_id = response.headers["X-Request-Id"]
                    self.assertTrue(json.load(response) == {**reply, "model": PUBLIC_MODEL},
                                    "the public JSON contained the wrong model or a changed choice or usage")
                self.check_upstream(request)
                self.expect_usage(request_id, "json_attempt_usage", "complete", raw, expected,
                                  upstream_id=reply["id"])

    def test_reconcile_cli_for_overlapping_attempt_logs(self):
        request_id = "period-" + secrets.token_hex(12)
        request = {"model": "ds-flash", "messages": [{"role": "user", "content": "billing period"}]}
        for attempt_id, hit, miss, output in [("first", 80, 20, 12), ("second", 5, 25, 3)]:
            raw = {"prompt_tokens": hit + miss, "prompt_cache_hit_tokens": hit, "prompt_cache_miss_tokens": miss,
                   "completion_tokens": output, "total_tokens": hit + miss + output}
            expected = {**FULL_ACCOUNT, "inputTokens": hit + miss, "cacheHitTokens": hit, "cacheMissTokens": miss,
                        "outputTokens": output, "totalTokens": hit + miss + output}
            self.upstream.json_reply = (200, {"id": UPSTREAM_ID, "model": VENDOR_MODEL, "choices": [], "usage": raw})
            headers = {"X-Request-Id": request_id, "X-Attempt-Id": attempt_id,
                       "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 10000), "X-Gateway-Endpoint-Id": "ds-flash"}
            with post(self.protocol, "/internal/chat/completions", request, headers) as response:
                self.assertEqual(response.status, 200)
                self.assertEqual(json.load(response)["usage"], raw)
            self.check_upstream(request)
            self.expect_usage(request_id, "json_attempt_usage", "complete", raw, expected, attempt_id=attempt_id)

        starts = f"attempt_started requestId={request_id} attemptId="
        finishes = f"json_attempt_usage requestId={request_id} attemptId="
        logs = self.protocol_log.read_text(encoding="utf-8").splitlines(keepends=True)
        period = [line for line in logs if starts in line or finishes in line]
        self.assertEqual(len(period), 4)
        with tempfile.TemporaryDirectory() as tmp:
            primary, overlap, partial = (Path(tmp) / name for name in ("primary.log", "overlap.log", "partial.log"))
            primary.write_text("".join(period), encoding="utf-8")
            overlap.write_text("".join(line for line in period if finishes in line), encoding="utf-8")
            partial.write_text("".join(line for line in period if finishes + "second " not in line), encoding="utf-8")
            # The provider's independent period statement comes from the two mock upstream calls.
            statement = (85, 45, 15)
            matched = run_report([primary, overlap], statement, 0)
            self.assertEqual((matched["status"], matched["confirmedAttempts"], matched["pendingAttempts"]),
                             ("matched", 2, []))
            self.assertEqual(matched["localConfirmed"], {"cacheHitTokens": 85, "cacheMissTokens": 45, "outputTokens": 15})
            mismatch = run_report([primary, overlap], (45, 85, 15), 1)
            self.assertEqual(mismatch["status"], "mismatch")
            self.assertEqual(mismatch["difference"], {"cacheHitTokens": 40, "cacheMissTokens": -40, "outputTokens": 0})
            pending = run_report([partial], (80, 20, 12), 1)
            self.assertEqual((pending["status"], pending["confirmedAttempts"]), ("pending", 1))
            self.assertFalse(any(pending["difference"].values()))
            self.assertEqual(pending["pendingAttempts"],
                             [{"requestId": request_id, "attemptId": "second", "status": "missing_terminal"}])
            # A contradictory copy under the same attempt ID must also block a match at zero difference.
            first_record = next(line for line in period if finishes + "first " in line)
            overlap.write_text(first_record.replace(finishes + "first ", finishes + "second ", 1), encoding="utf-8")
            conflict = run_report([primary, overlap], (80, 20, 12), 1)
            self.assertEqual((conflict["status"], conflict["confirmedAttempts"]), ("pending", 1))
            self.assertEqual(conflict["pendingAttempts"],
                             [{"requestId": request_id, "attemptId": "second", "status": "conflicting_records"}])

    def test_unknown_public_model(self):
        # Control has published only the test alias to this Gateway.
        for name in ("not-configured", "deepseek-flash", "deepseek-v4-pro"):
            with self.chat({"model": name, "messages": [{"role": "user", "content": "hello"}]}) as response:
                self.assertEqual(response.status, 403)
        self.assertTrue(self.upstream.calls.empty(), "unroutable model reached DeepSeek")

    def test_chunked_request_size(self):
        limit = 1024 * 1024
        request = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": ""}]}
        prefix_size = len(json.dumps(request).encode())
        for size, expected_status in ((limit, 200), (limit + 1, 413)):
            with self.subTest(size=size):
                request["messages"][0]["content"] = "a" * (size - prefix_size)
                wire = json.dumps(request).encode()
                chunks = (wire[offset:offset + 8192] for offset in range(0, len(wire), 8192))
                with closing(http.client.HTTPConnection(HOST, self.gateway, timeout=15)) as conn:
                    conn.request("POST", "/gateway/v1/chat/completions", body=chunks, encode_chunked=True,
                                 headers=fixture_headers(self.gateway, {"Content-Type": "application/json"}))
                    with conn.getresponse() as response:
                        self.assertEqual(response.status, expected_status)
                        request_id = response.headers["X-Request-Id"]
                        response.read()
                if expected_status == 200:
                    self.check_upstream(request)
                    self.expect_usage(request_id, "json_attempt_usage", "complete", USAGE, FULL_ACCOUNT)
                else:
                    self.assertTrue(self.upstream.calls.empty(), "oversized body reached DeepSeek")

    @classmethod
    def check_stopped_services(cls):
        gateway_log = cls.gateway_log.read_text(encoding="utf-8", errors="replace") if cls.gateway_log.exists() else ""
        protocol_log = cls.protocol_log.read_text(encoding="utf-8", errors="replace") if cls.protocol_log.exists() else ""
        if "IllegalReferenceCountException" in gateway_log:
            raise AssertionError("Gateway released an already released request buffer")
        if any(marker in log for marker in cls.private_markers for log in (gateway_log, protocol_log)):
            raise AssertionError("A service logged a private prompt, credential or client cookie")
        for (request_id, attempt_id), expected_event in cls.accounted_requests.items():
            observed = [event for event in ("json_attempt_usage", "sse_attempt_usage")
                        for record in attempt_records(protocol_log, event, request_id)
                        if record.partition(" ")[0] == attempt_id]
            if observed != [expected_event]:
                raise AssertionError(f"Expected exactly one usage record for {request_id} / {attempt_id}")
        for (request_id, attempt_id), (api, endpoint, status, upstream_http_id) in cls.gateway_traces.items():
            ids = f"requestId={request_id} attemptId={attempt_id}"
            check_log_context(gateway_log, ids, (f"gateway_request_started api={api}", f"gateway_request_finished api={api}"))
            usage_event = cls.accounted_requests[request_id, attempt_id]
            events = ["protocol_request_received api=", f"attempt_started {ids} ", f"{usage_event} {ids} ",
                      f"Protocol response finished {ids} ",
                      f"upstream_response endpointId={endpoint} status={status} providerRequestId={upstream_http_id}"]
            if request_id in cls.detached_requests:
                events.append(f"sse_downstream_detached {ids}")
            check_log_context(protocol_log, ids, events)
        all_messages = []
        while not cls.upstream.request_messages.empty():
            all_messages.append(cls.upstream.request_messages.get_nowait())
        for request_id, messages in cls.detached_requests.items():
            if all_messages.count(messages) != 1:
                raise AssertionError(f"Expected exactly one upstream POST for {request_id}")

    def check_endpoint_usage(self, log, request_id, endpoint, upstream_id, usage, status, output):
        records = attempt_records(log, "json_attempt_usage", request_id)
        self.assertEqual(len(records), 1)
        fields = records[0].partition(" reason=complete reconciliation=")[2]
        counts, end = json.JSONDecoder().raw_decode(fields)
        self.assertEqual((counts["providerId"], counts["endpointId"], counts["model"], counts["providerResponseId"]),
                         (endpoint["providerId"], endpoint["id"], endpoint["model"], upstream_id))
        self.assertEqual((counts["status"], counts["outputTokens"]), (status, output))
        raw = fields[end:]
        self.assertTrue(raw.startswith(" usage="))
        self.assertEqual(json.loads(raw[len(" usage="):]), usage)

    def test_dispatches_two_providers_in_one_protocol(self):
        fixture = {**self.primary_endpoint, "id": "dispatch-fixture", "protocol": "openai-chat",
                   "providerId": "fixture-operator", "model": "configured-fixture-model", "usage-format": "fixture"}
        catalog = endpoint_catalog(self.primary_endpoint, fixture)
        config = {**self.protocol_env, "SPRING_APPLICATION_JSON": json.dumps({"protocol": catalog})}
        upstream_id = fixture["id"] + "-completion"
        request = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": "provider dispatch"}]}
        with tempfile.TemporaryDirectory() as directory:
            with service("protocol", config, directory, include_test_classes=True) as protocol:
                gateway_env = {"GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}",
                               "GATEWAY_CHAT_MODEL": PUBLIC_MODEL, "GATEWAY_CHAT_ENDPOINT": fixture["id"]}
                with service("gateway", gateway_env, directory) as gateway:
                    with post(gateway, "/gateway/v1/chat/completions", request) as response:
                        if response.status != 200:
                            self.fail(f"Fixture dispatch status {response.status}: {response.read()!r}")
                        fixture_request_id = response.headers["X-Request-Id"]
                        self.assertEqual(
                            json.load(response), {"id": upstream_id, "model": PUBLIC_MODEL, "usage": {"generated_units": 7}},
                        )
                    with post(gateway, "/gateway/v1/chat/completions", {**request, "fixture_internal_error": True}) as response:
                        self.assertEqual(response.status, 500)
                        error = json.load(response)["error"]
                        self.assertEqual((error["type"], error["message"]), ("server_error", "Internal Server Error"))
                self.assertTrue(self.upstream.calls.empty(), "fixture request reached DeepSeek")
                stall_headers = {"X-Request-Id": "fixture-stall", "X-Attempt-Id": "stalled-attempt",
                                 "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 600), "X-Gateway-Endpoint-Id": fixture["id"]}
                stalled = {**request, "fixture_stall": True}
                with post(protocol, "/internal/chat/completions", stalled, stall_headers) as response:
                    self.assertEqual(response.status, 504)
                    self.assertEqual(json.load(response)["error"]["code"], 504)
                with post_endpoint(protocol, self.primary_endpoint["id"], request, "dispatch-deepseek") as response:
                    self.assertEqual(response.status, 200)
                    self.assertEqual(json.load(response)["id"], UPSTREAM_ID)
                self.check_upstream(request)
                for port, endpoint in ((protocol, "unknown-endpoint"), (self.protocol, fixture["id"])):
                    with self.subTest(endpoint=endpoint):
                        self.check_unknown_endpoint(port, endpoint, request)

            log = (Path(directory) / "protocol.log").read_text(encoding="utf-8", errors="replace")
            stall_ids = "requestId=fixture-stall attemptId=stalled-attempt"
            check_log_context(log, stall_ids, ["fixture_stall_cancelled", f"Protocol response finished {stall_ids} status=504"])
            self.assertFalse(attempt_records(log, "attempt_started", "fixture-stall"))
            self.check_endpoint_usage(log, fixture_request_id, fixture, upstream_id,
                                        {"generated_units": 7}, "incomplete", 7)
            self.assertFalse(attempt_records(log, "json_attempt_usage", "dispatch-unknown"))

    def check_unknown_endpoint(self, port, endpoint, request):
        with post_endpoint(port, endpoint, request, "dispatch-unknown") as response:
            self.assertEqual(response.status, 400)
        self.assertTrue(self.upstream.calls.empty(), "unknown endpoint reached DeepSeek")

    def test_openai_chat_endpoints_isolate_models_and_credentials(self):
        primary = self.primary_endpoint
        alternate = {**primary, "id": "deepseek-alternate", "api-key-env": "SMOKE_ALTERNATE_KEY"}
        second_model = {**primary, "id": "deepseek-second-model", "model": "other-test-model"}
        alternate_key, secondary_key = ("offline-" + secrets.token_hex(16) for _ in range(2))
        with fake_deepseek() as other, tempfile.TemporaryDirectory() as directory:
            secondary = {**primary, "id": "reseller-beta", "providerId": "reseller", "model": "beta-chat",
                         "base-url": f"http://{HOST}:{other.server_port}", "api-key-env": "SMOKE_SECONDARY_KEY",
                         "usage-format": "deepseek"}
            missing = {**secondary, "id": "missing-key", "api-key-env": "SMOKE_UNSET_KEY"}
            config = {**self.protocol_env, alternate["api-key-env"]: alternate_key,
                      secondary["api-key-env"]: secondary_key,
                      "SPRING_APPLICATION_JSON": json.dumps({"protocol": endpoint_catalog(primary, alternate, second_model, secondary, missing)})}
            usage = {"prompt_tokens": 8, "prompt_cache_hit_tokens": 2, "prompt_cache_miss_tokens": 6,
                     "completion_tokens": 3, "total_tokens": 11}
            secondary_reply = {"id": "beta-completion", "model": secondary["model"], "choices": [], "usage": usage}
            other.json_reply = (200, secondary_reply)
            attempts = []
            with service("protocol", config, directory, controlled_shutdown=True) as (port, process), ThreadPoolExecutor(max_workers=3) as pool:
                missing_request = {"messages": [{"role": "user", "content": "missing key"}]}
                with post_endpoint(port, missing["id"], missing_request, "missing-key-request") as response:
                    self.assertEqual(response.status, 503)
                self.assertTrue(self.upstream.calls.empty() and other.calls.empty(), "missing key reached an upstream")

                def call(entry):
                    index, (endpoint, server, key) = entry
                    request_id = f"parallel-{index}-{endpoint['id']}"
                    request = {"messages": [{"role": "user", "content": request_id}]}
                    with post_endpoint(port, endpoint["id"], request, request_id) as response:
                        self.assertEqual(response.status, 200)
                        reply = json.load(response)
                    expected = (UPSTREAM_ID, USAGE) if server is self.upstream else (secondary_reply["id"], usage)
                    self.assertEqual((reply["id"], reply["usage"]), expected)
                    self.assertEqual(reply["model"], endpoint["model"])
                    return request_id, (endpoint, server, key, request, reply)

                routes = [(primary, self.upstream, self.fake_key), (alternate, self.upstream, alternate_key),
                          (second_model, self.upstream, self.fake_key), (secondary, other, secondary_key)]
                pending = dict(pool.map(call, enumerate(routes + routes[::-1])))
                # Correlate using the message so the two keys at one endpoint may arrive in either order.
                for server in (self.upstream, other):
                    while not server.calls.empty():
                        observed = server.calls.get_nowait()
                        request_id = observed[1]["messages"][0]["content"]
                        self.assertTrue(request_id in pending, "unexpected or duplicate upstream POST")
                        endpoint, target, key, request, reply = pending.pop(request_id)
                        self.assertIs(server, target)
                        self.check_upstream_call(observed, request, endpoint["model"], key)
                        attempts.append((request_id, endpoint, reply))
                self.assertFalse(list(pending), "upstream POST missing")
            log = (Path(directory) / "protocol.log").read_text(encoding="utf-8", errors="replace")
            self.assertTrue(all(key not in log for key in (self.fake_key, alternate_key, secondary_key)),
                            "credential in Protocol log")
            self.assertEqual(process.returncode, 0, "Protocol must drain before checking the final log")
            for request_id, endpoint, reply in attempts:
                self.check_endpoint_usage(log, request_id, endpoint, reply["id"], reply["usage"],
                                            "consistent", reply["usage"]["completion_tokens"])

    def test_internal_id_validation(self):
        valid = {"X-Request-Id": "local-request", "X-Attempt-Id": "local-attempt",
                 "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 30000), "X-Gateway-Endpoint-Id": "ds-flash"}
        request = {**native_request("messages", "validate context"), "model": "ds-flash"}
        for field in ("X-Request-Id", "X-Attempt-Id"):
            for value in (None, "", "invalid id", "a" * 127 + "!", "a" * 129, "\x80", "é"):
                with self.subTest(field=field, value=value):
                    headers = valid.copy()
                    if value is None:
                        del headers[field]
                    else:
                        headers[field] = value
                    with post(self.protocol, "/internal/messages", request, headers) as response:
                        self.assertEqual(response.status, 400)
                        self.assertNotIn("request_id", json.load(response))
            duplicate = {**valid, field.lower(): "other"}
            with post(self.protocol, "/internal/messages", request, duplicate) as response:
                self.assertEqual(response.status, 400)
        valid_chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._:-"
        for value in ("a", (valid_chars * 2)[:128]):
            # An expired deadline gives a valid delegation a 504 without contacting the model.
            headers = {"X-Request-Id": value, "X-Attempt-Id": value, "X-Request-Deadline-Ms": "1", "X-Gateway-Endpoint-Id": "ds-flash"}
            with post(self.protocol, "/internal/messages", request, headers) as response:
                self.assertEqual(response.status, 504)
                self.assertEqual((response.headers["X-Request-Id"], response.headers["X-Attempt-Id"]), (value, value))
        delegated = {**valid, "X-Gateway-Public-Model": PUBLIC_MODEL, "X-Request-Deadline-Ms": "broken"}
        with post(self.protocol, "/internal/messages", request, delegated) as response:
            self.assertEqual(response.status, 500)  # Gateway owns the deadline on behalf of the public caller.
            self.assertEqual(json.load(response)["error"]["type"], "api_error")
        self.assertTrue(self.upstream.calls.empty())

    def test_request_finish_before_dispatch(self):
        request_id = "missing-deadline"
        attempt_id = "unsubmitted"
        headers = {"X-Request-Id": request_id, "X-Attempt-Id": attempt_id}
        with post(self.protocol, "/internal/chat/completions", {"model": "ds-flash"}, headers) as response:
            self.assertEqual(response.status, 400)
            response.read()
        finished = self.wait_protocol_record("Protocol response finished", request_id, time.monotonic() + 3, attempt_id)
        self.assertEqual(finished, f"{attempt_id} status=400 signal=onComplete")
        for event in ("attempt_started", "json_attempt_usage", "sse_attempt_usage"):
            self.assertFalse(self.protocol_records(event, request_id))
        self.assertTrue(self.upstream.calls.empty())

    def test_protocol_routes_only_by_endpoint_header(self):
        headers = {"X-Request-Id": "endpoint-contract", "X-Attempt-Id": "attempt",
                   "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 30000)}
        # A real endpoint in the body cannot select a target. A public delegation must also match its authorised alias.
        body = {"model": "ds-flash", "messages": [{"role": "user", "content": "endpoint contract"}]}
        for metadata, status in (
            ({}, 400),
            ({"X-Gateway-Endpoint-Id": "%0D"}, 400),
            ({"X-Gateway-Endpoint-Id": "ds-flash", "x-gateway-endpoint-id": "ds-pro"}, 400),
            ({"X-Gateway-Public-Model": "ds-flash"}, 500),
            ({"X-Gateway-Public-Model": PUBLIC_MODEL, "X-Gateway-Endpoint-Id": "ds-flash"}, 500),
            ({"X-Gateway-Public-Model": "ds-flash", "X-Gateway-Endpoint-Id": "unpublished"}, 503),
        ):
            with post(self.protocol, "/internal/chat/completions", body, {**headers, **metadata}) as response:
                self.assertEqual(response.status, status, metadata)
                response.read()
        self.assertTrue(self.upstream.calls.empty())

    def test_expired_delegation(self):
        headers = {"X-Request-Id": "smoke-request", "X-Attempt-Id": "smoke-attempt", "X-Request-Deadline-Ms": "1", "X-Gateway-Endpoint-Id": "ds-flash"}
        message = "Gateway Timeout"
        cases = [
            ("chat/completions", "ds-flash", {"error": {"message": message, "type": "upstream_error", "code": 504}}),
            ("responses", "ds-flash", {"error": {"message": message, "type": "server_error"}}),
            ("messages", "ds-flash", {"type": "error", "request_id": headers["X-Request-Id"],
                                              "error": {"message": message, "type": "timeout_error"}}),
        ]
        for api, endpoint, expected in cases:
            with self.subTest(api=api):
                body = {"input": "expired"} if api == "responses" else {
                    "messages": [{"role": "user", "content": "expired"}], "max_tokens": 4}
                with post(self.protocol, f"/internal/{api}", {**body, "model": endpoint}, headers) as response:
                    self.assertEqual(response.status, 504)
                    self.assertEqual(response.headers.get("X-Request-Id"), headers["X-Request-Id"])
                    self.assertEqual(response.headers.get("X-Attempt-Id"), headers["X-Attempt-Id"])
                    self.assertEqual(json.load(response), expected)
        self.assertTrue(self.upstream.calls.empty(), "expired delegation reached DeepSeek")


class PublicModelRoutesSmoke(ClusterCase, AttemptLogChecks):
    def setUp(self):
        self.resources = ExitStack()
        self.addCleanup(self.resources.close)
        self.directory = self.resources.enter_context(tempfile.TemporaryDirectory())
        self.protocol_log = Path(self.directory) / "protocol.log"
        self.key_a, self.key_b = (secrets.token_hex(24) for _ in range(2))
        if self.reusing:
            self.upstream, self.key_a, self.protocol_log = self.cluster.peer
            reset_deepseek(self.upstream)
        else:
            scope = self.cluster.stack if self.shared else self.resources
            self.upstream = scope.enter_context(fake_deepseek())
        self.base = f"http://{HOST}:{self.upstream.server_port}"
        self.metrics_token = secrets.token_urlsafe(24)
        self.accounted_requests = {}

    def start_routes(self, protocol_env, models=None):
        config = {**protocol_env, "LOGGING_LEVEL_ORG_ZOOWAY_PROTOCOL_LLM": "DEBUG"}
        if not self.shared:
            protocol = self.resources.enter_context(service("protocol", config, self.directory))
            return self.start_gateway(protocol, models)
        # Only Protocol and the reset mock persist. Each Gateway gets a fresh
        # loopback Control, team, client Key, event log and metrics token.
        if not self.reusing:
            stack = self.cluster.stack
            folder = stack.enter_context(service_directory())
            self.protocol_log = Path(folder) / "protocol.log"
            self.cluster.peer = self.upstream, self.key_a, self.protocol_log
            self.cluster.config = config
            self.cluster.protocol = stack.enter_context(service("protocol", config, folder))
        self.assertTrue(self.cluster.config == config, "Only identical Protocol settings may share a JVM")
        return self.start_gateway(self.cluster.protocol, models)

    def start_gateway(self, protocol, models, *, retry=False):
        config = {"GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}",
                  "ZOOWAY_METRICS_TOKEN": self.metrics_token}
        if retry:
            config["SMOKE_CHAT_RETRY"] = "true"
        if models is not None:
            config["SPRING_APPLICATION_JSON"] = json.dumps({"gateway": {"models": models}})
        return self.resources.enter_context(service("gateway", config, self.directory))

    def test_gateway_replays_exact_body_with_selected_endpoint_header(self):
        calls = queue.Queue()

        class ProtocolProbe(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                calls.put((self.path, self.headers, request_body(self)))
                primary = self.headers.get("X-Gateway-Endpoint-Id") == "ds-flash"
                self.send_response(502 if primary else 200)
                if primary:
                    self.send_header("X-Gateway-Failover", "unexpected_event_stream")
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"{}")

        probe = self.resources.enter_context(ThreadingHTTPServer((HOST, 0), ProtocolProbe))
        worker = self.resources.enter_context(ThreadPoolExecutor(max_workers=1))
        worker.submit(probe.serve_forever)
        self.resources.callback(probe.shutdown)
        model = "客服"
        gateway = self.start_gateway(probe.server_port, [{"name": model, "chat-endpoint": "ds-flash", "chat-fallbacks": ["ds-pro"]}],
                                     retry=True)
        path = "/gateway/v1/chat/completions"
        # Preserve escaped names, structure inside strings, duplicate routing fields, whitespace and numeric spelling.
        wire = (br'{ "messages":[{"model":"nested","stream":true,"content":"\"model\":{},[]"}],'
                b'\r\n' + br'"model":"ignored","str\u0065am":true,"extra":1.2500e+002,"stream":false,"\u006dodel":"\u5ba2\u670d" }')
        with post(gateway, path, wire, CALLER_CONTEXT) as response:
            self.assertEqual(response.status, 200)
            request_id = response.headers["X-Request-Id"]
            response.read()
        attempts = []
        for expected in ("ds-flash", "ds-pro"):
            internal_path, headers, received = calls.get(timeout=1)
            self.assertEqual((internal_path, received), ("/internal/chat/completions", wire))
            self.assertEqual(headers.get_all("X-Gateway-Endpoint-Id"), [expected])
            self.assertEqual(headers.get_all("X-Gateway-Public-Model"), [quote(model, safe="")])
            self.assertEqual(headers["X-Request-Id"], request_id)
            attempts.append(headers["X-Attempt-Id"])
        self.assertNotEqual(attempts[0], attempts[1])
        for invalid in (wire + b"{}", wire[:-1], b'{"nested":{"model":"ds-flash"}}'):
            with post(gateway, path, invalid) as response:
                self.assertEqual(response.status, 400)
        with post(gateway, path, wire, {"Content-Type": "text/plain"}) as response:
            self.assertEqual(response.status, 415)
        self.assertTrue(calls.empty())

    def check_profile_rejection(self, gateway, body, status):
        with post(gateway, "/gateway/v1/chat/completions", body, CALLER_CONTEXT) as response:
            self.assertEqual(response.status, status)
            request_id = response.headers["X-Request-Id"]
            error = json.load(response)["error"]
            self.assertEqual(error["type"], "invalid_request_error" if status == 400 else "server_error")
            self.assertNotIn("private-profile-prompt", error["message"])
        self.assertTrue(self.upstream.calls.empty(), "rejected parameters reached the upstream")
        self.assertFalse(self.protocol_records("attempt_started", request_id), "rejected request opened a billable attempt")

    @share_cluster
    def test_deepseek_chat_documented_parameters_and_defaults(self):
        gateway = self.start_routes({"DEEPSEEK_BASE_URL": self.base, "DEEPSEEK_API_KEY": self.key_a})
        model = "deepseek-flash"
        body = {"model": model, "messages": [{"role": "user", "content": "private-profile-prompt"}]}
        tool = {"type": "function", "function": {"name": "get_time"}}
        for fields in (
            {"stream": "false"}, {"stream_options": {}}, {"stream": None, "stream_options": {"include_usage": False}},
            {"top_p": 0}, {"temperature": 2.01}, {"max_tokens": 393217}, {"max_tokens": 1 << 80},
            {"logprobs": True, "top_logprobs": 21}, {"top_logprobs": 0},
            {"stop": []}, {"stop": ["a"] * 17}, {"stop": [""]}, {"stop": "界" * 171}, {"user_id": "界" * 171},
            {"thinking": {}}, {"response_format": {"type": "unknown"}}, {"reasoning_effort": "fastest"},
            {"tools": [tool, {**tool, "function": {**tool["function"], "description": "duplicate"}}]},
            {"tools": [{"type": "function", "function": {"name": "bad name"}}]},
            {"tool_choice": "required", "tools": [tool]},
            {"messages": [{"role": "latest_reminder", "content": "now"}]},
            {"messages": [{"role": "tool", "content": "missing tool id"}]},
            {"messages": [{"role": "user", "content": [{"type": "file", "file_id": "a", "file_data": "b"}]}]},
            {"messages": [{"role": "user", "content": [{"type": "file", "file_id": "file-api-fixture"}]}]},
            {"messages": [{"role": "user", "content": [{"type": "image_url", "image_url": {"url": "https://a/" + "x" * 8192}}]}]},
        ):
            with self.subTest(invalid=tuple(fields)):
                self.check_profile_rejection(gateway, {**body, **fields}, 400)
        outside_boundary = json.dumps({**body, "temperature": "exact"}).replace('"exact"', "2.00000000000000000000001")
        self.check_profile_rejection(gateway, outside_boundary.encode(), 400)

        self.upstream.json_reply = 200, {"id": UPSTREAM_ID, "model": model, "usage": USAGE}
        for fields in (
            {}, {"stream": None}, {"stream": False, "stream_options": None}, {"stream": True, "stream_options": {"include_usage": True}},
            {"max_tokens": None, "temperature": 0, "top_p": 1}, {"max_tokens": 393216, "logprobs": True, "top_logprobs": 0},
            {"stop": ["界" * 170 + "ok"] * 16, "user_id": "界" * 170 + "ok"},
            {"thinking": None, "reasoning_effort": "xhigh", "response_format": None, "new_relay_extension": {"keep": 1}},
            {"tool_choice": "required", "reasoning_effort": "none", "tools": [tool]},
            {"tool_choice": "required", "tools": [{"type": "deepseek_web_search"}]},
            {"messages": [{"role": "latest_reminder", "content": "now"},
                          {"role": "user", "content": [{"type": "file", "file_data": "data:image/png;base64,AA=="}]}]},
        ):
            with self.subTest(valid=tuple(fields)):
                request = {**body, **fields}
                with post(gateway, "/gateway/v1/chat/completions", request, CALLER_CONTEXT) as response:
                    self.assertEqual(response.status, 200)
                    self.assertEqual(json.load(response)["model"], model)
                # Check the actual wire body, including absence, explicit null, and untouched extensions.
                self.check_upstream_call(self.upstream.calls.get(timeout=1), request, model, self.key_a)

    def test_configured_relay_rule_separates_public_and_supplier_limits(self):
        rule_file = Path(self.directory) / "relay.json"
        rule_file.write_text(json.dumps({"properties": {
            "relay_budget": {"type": "integer", "maximum": 4}, "unsupported_option": False,
            "model": {"enum": ["strict", "wire"]},
        }}), encoding="utf-8")
        provider = {"id": "relay", "base-url": self.base,
                    "protocols": [{"id": "openai-chat", "usage-format": "deepseek", "request-profile": "relay-policy"}],
                    "endpoints": [{"id": "target", "model": "wire", "api-key-env": "SMOKE_RELAY_KEY"},
                                  {"id": "target-plus", "model": "wire-plus", "api-key-env": "SMOKE_RELAY_KEY",
                                   "request-profiles": {"openai-chat": "openai-chat"}}]}
        config = {"protocol": {"providers": [provider], "validation-profiles": {"relay-policy": rule_file.as_uri()},
                               "public-models": [{"name": "strict", "request-profiles": {"openai-chat": "relay-policy"}}]}}
        models = [{"name": "strict", "chat-endpoint": "target"}, {"name": "wide", "chat-endpoint": "target"},
                  {"name": "plus", "chat-endpoint": "target-plus"}]
        gateway = self.start_routes({"SPRING_APPLICATION_JSON": json.dumps(config), "SMOKE_RELAY_KEY": self.key_a,
                                     "PROTOCOL_MAX_DELEGATION_REQUEST_SIZE": "2KB"}, models)
        for public, status in (("strict", 400), ("wide", 503)):
            body = {"model": public, "messages": [{"role": "user", "content": "private-profile-prompt"}]}
            for extra in ({"relay_budget": 5}, {"unsupported_option": None}):
                with self.subTest(public=public, option=tuple(extra)):
                    self.check_profile_rejection(gateway, {**body, **extra}, status)
            accepted = {**body, "relay_budget": 4, "another_extension": True}
            self.upstream.json_reply = 200, {"id": UPSTREAM_ID, "model": "wire", "usage": USAGE}
            with post(gateway, "/gateway/v1/chat/completions", accepted) as response:
                self.assertEqual(response.status, 200)
                self.assertEqual(json.load(response)["model"], public)
            self.check_upstream_call(self.upstream.calls.get(timeout=1), accepted, "wire", self.key_a)
        self.check_profile_rejection(gateway, {**body, "padding": "x" * 3000}, 503)
        other = {**body, "model": "plus", "relay_budget": 5}
        with post(gateway, "/gateway/v1/chat/completions", other) as response:
            self.assertEqual(response.status, 200)
        self.check_upstream_call(self.upstream.calls.get(timeout=1), other, "wire-plus", self.key_a)

    def test_public_validation_changes_with_only_a_protocol_restart(self):
        public = "team/闪电+%2F"
        models = [{"name": name, "chat-endpoint": "ds-flash"} for name in (public, "standard")]
        request = {"model": public, "messages": [{"role": "user", "content": "hello"}], "max_tokens": 5}
        env = {"DEEPSEEK_BASE_URL": self.base, "DEEPSEEK_API_KEY": self.key_a}
        self.upstream.json_reply = 200, {"id": UPSTREAM_ID, "model": "deepseek-flash", "usage": USAGE}
        with service("protocol", env, self.directory) as port:
            gateway = self.start_gateway(port, models)
            with post(gateway, "/gateway/v1/chat/completions", request) as response:
                self.assertEqual(response.status, 200)
                self.assertEqual(json.load(response)["model"], public)
            self.check_upstream_call(self.upstream.calls.get(timeout=1), request, "deepseek-flash", self.key_a)

        rule = Path(self.directory) / "short-chat.json"
        rule.write_text(json.dumps({"properties": {"max_tokens": {"maximum": 4}}}), encoding="utf-8")
        updated = {"validation-profiles": {"short-chat": rule.as_uri()},
                   "public-models": [{"name": public, "request-profiles": {"openai-chat": "short-chat"}}]}
        with service("protocol", {**env, "LOGGING_LEVEL_ORG_ZOOWAY_PROTOCOL_LLM": "DEBUG",
                                  "SPRING_APPLICATION_JSON": json.dumps({"protocol": updated})}, self.directory, port=port):
            self.check_profile_rejection(gateway, request, 400)
            other = {**request, "model": "standard"}
            with post(gateway, "/gateway/v1/chat/completions", other) as response:
                self.assertEqual(response.status, 200)
                self.assertEqual(json.load(response)["model"], "standard")
            self.check_upstream_call(self.upstream.calls.get(timeout=1), other, "deepseek-flash", self.key_a)

            # Protocol selects the public profile even if a delegated request supplies a different profile header.
            headers = {"X-Request-Id": "public-profile", "X-Attempt-Id": "attempt-1", "X-Gateway-Endpoint-Id": "ds-flash",
                       "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 30000),
                       "X-Gateway-Public-Model": quote(public, safe=""), "X-Gateway-Request-Profile": "openai-chat"}
            with post(port, "/internal/chat/completions", request, headers) as response:
                self.assertEqual(response.status, 400)
                self.assertIn("/max_tokens", json.load(response)["error"]["message"])
            self.assertTrue(self.upstream.calls.empty())

    def test_remote_gateway_switches_after_unexpected_sse(self):
        self.check_unexpected_sse_failover("remote")

    def test_embedded_gateway_switches_after_unexpected_sse(self):
        self.check_unexpected_sse_failover("embedded")

    def test_provider_and_endpoint_upstream_headers(self):
        properties = Path(self.directory) / "headers.properties"
        properties.write_text("\n".join((
            "protocol.providers[0].id=relay",
            f"protocol.providers[0].base-url={self.base}",
            "protocol.providers[0].protocols[0].id=openai-responses",
            "protocol.providers[0].protocols[1].id=anthropic-messages",
            f"protocol.providers[0].protocols[1].base-url={self.base}/anthropic",
            "protocol.providers[0].upstream-headers[X-Gateway-Region]=shared",
            "protocol.providers[0].upstream-headers[User-Agent]=relay/1",
            "protocol.providers[0].endpoints[0].id=account-a",
            "protocol.providers[0].endpoints[0].model=wire-model",
            "protocol.providers[0].endpoints[0].api-key-env=RELAY_A_KEY",
            "protocol.providers[0].endpoints[0].upstream-headers[user-agent]=account/2",
            "protocol.providers[0].endpoints[0].upstream-headers[X-Partner-Token]=${SMOKE_PARTNER_HEADER}",
            "protocol.providers[0].endpoints[1].id=account-b",
            "protocol.providers[0].endpoints[1].model=wire-model",
            "protocol.providers[0].endpoints[1].api-key-env=RELAY_B_KEY",
        )), encoding="utf-8")
        partner_token = secrets.token_hex(24)
        env = {"SPRING_CONFIG_ADDITIONAL_LOCATION": properties.as_uri(), "RELAY_A_KEY": self.key_a,
               "RELAY_B_KEY": self.key_b, "SMOKE_PARTNER_HEADER": partner_token}
        accounts = {
            "account-a": (self.key_a, {"X-Gateway-Region": "shared", "User-Agent": "account/2", "X-Partner-Token": partner_token}),
            "account-b": (self.key_b, {"X-Gateway-Region": "shared", "User-Agent": "relay/1"}),
        }
        models = [{"name": name, "responses-endpoint": name, "messages-endpoint": name} for name in accounts]
        routes = [{"id": "relay", "base-url": self.base, "protocols": [{"id": "openai-responses"}, {"id": "anthropic-messages"}],
                   "endpoints": [{"id": name, "model": "wire-model", "api-key-env": key}
                                 for name, key in (("account-a", "RELAY_A_KEY"), ("account-b", "RELAY_B_KEY"))]}]
        protocol = self.resources.enter_context(service("protocol", env, self.directory, include_test_classes=True, catalog_providers=routes))
        gateway = self.start_gateway(protocol, models)
        caller = {**CALLER_CONTEXT, "Host": "caller.invalid", "Accept": "application/json, text/event-stream",
                  "X-Gateway-Region": "caller", "User-Agent": "caller/3", "X-Partner-Token": "caller",
                  "Cookie": "session=caller", "Forwarded": "proto=https", "baggage": "tenant=caller",
                  "X-Unrelated": "caller",
                  "anthropic-version": "2023-06-01", "anthropic-beta": "caller-feature"}
        for api, public in product(NATIVE_PATHS, accounts):
            with self.subTest(api=api, account=public):
                token, expected = accounts[public]
                request = {**native_request(api, "headers"), "model": public}
                self.upstream.json_reply = 200, native_reply(api)
                with post(gateway, f"/gateway/v1/{api}", request, caller) as response:
                    self.assertEqual(response.status, 200)
                    self.assertEqual(json.load(response)["model"], public)
                _, headers = self.check_upstream_call(
                    self.upstream.calls.get(timeout=1), request, "wire-model", token, api, caller, custom_headers=expected,
                )
                self.assertEqual(headers["Host"], f"{HOST}:{self.upstream.server_port}")
        for path in Path(self.directory).rglob("*"):
            if path.suffix in (".log", ".jsonl"):
                self.assertTrue(partner_token not in path.read_text(encoding="utf-8", errors="replace"), "upstream header in logs")

    def test_invalid_upstream_header_config_fails_at_startup(self):
        endpoint = {"id": "bad-relay", "providerId": "relay", "usage-format": "deepseek", "protocol": "openai-chat",
                      "model": "wire-model", "api-key-env": "RELAY_KEY", "base-url": self.base}
        for name, value, reason in (
            ("hOsT", self.key_a, "Reserved upstream header"),
            ("Authorization", self.key_a, "Reserved upstream header"),
            ("X-Gateway-Public-Model", self.key_a, "Reserved upstream header"),
            ("X-Gateway-Endpoint-Id", self.key_a, "Reserved upstream header"),
            ("[Bad Name]", self.key_a, "Invalid upstream header name"),
            ("X-Partner-Token", self.key_a + "\r\nX-Other: value", "Invalid or unresolved upstream header"),
            ("X-Partner-Token", "${SMOKE_MISSING_HEADER}", "Invalid or unresolved upstream header"),
        ):
            with self.subTest(header=name, reason=reason):
                config = json.dumps({"protocol": endpoint_catalog({**endpoint, "upstream-headers": {name: "${SMOKE_HEADER_VALUE}"}})})
                env = {"SPRING_APPLICATION_JSON": config, "SMOKE_HEADER_VALUE": value}
                with self.assertRaises(RuntimeError), service("protocol", env, self.directory):
                    self.fail("Protocol accepted invalid upstream headers")
                log = self.protocol_log.read_text(encoding="utf-8", errors="replace")
                self.assertIn(reason, log)
                self.assertTrue(self.key_a not in log, "rejected header value in startup diagnostics")

    def test_header_generator_config_checked_at_startup(self):
        provider = {"id": "relay", "base-url": self.base, "protocols": [{"id": "openai-chat", "usage-format": "deepseek"}],
                    "endpoints": [{"id": "A", "model": "model", "api-key-env": "MOCK_KEY"}]}
        for settings, reason in (
                ({"upstream-header-generators": {"Date": "unknown"}}, "Unknown header generator"),
                ({"upstream-header-generators": {"Authorization": "http-date"}}, "Reserved upstream header"),
                ({"upstream-headers": {"Date": "fixed"}, "upstream-header-generators": {"date": "http-date"}}, "Duplicate upstream header")):
            with self.subTest(reason=reason):
                config = {"protocol": {"providers": [{**provider, **settings}]}}
                with self.assertRaises(RuntimeError), service("protocol", {"SPRING_APPLICATION_JSON": json.dumps(config)}, self.directory):
                    self.fail("Protocol accepted invalid generated headers")
                self.assertIn(reason, self.protocol_log.read_text(encoding="utf-8"))

    def check_unexpected_sse_failover(self, mode):
        backup = self.resources.enter_context(fake_deepseek())
        models = [{"name": "public-chat", "chat-endpoint": "relay-a", "chat-fallbacks": ["relay-b"]}]
        endpoints = [{"id": name, "providerId": name, "usage-format": "deepseek", "protocol": "openai-chat", "base-url": url,
                        "model": name, "api-key-env": key} for name, url, key in (
                            ("relay-a", self.base, "RELAY_A_KEY"), ("relay-b", f"http://{HOST}:{backup.server_port}", "RELAY_B_KEY"))]
        a_headers = {"X-A-Account": "first-account"}
        b_headers = {"X-B-Region": "backup-region"}
        endpoints[0]["upstream-headers"] = a_headers
        endpoints[1]["upstream-headers"] = b_headers
        config = {"protocol": endpoint_catalog(*endpoints), "gateway": {"models": models}}
        policy = {"defaultStatuses": [504], "endpointStatuses": {"relay-a": [429, 503], "relay-b": []}}
        env = {"SPRING_APPLICATION_JSON": json.dumps(config), "RELAY_A_KEY": self.key_a, "RELAY_B_KEY": self.key_b,
               "SMOKE_CHAT_FAILOVER": json.dumps(policy), "SMOKE_CHAT_RETRY": "true", "ZOOWAY_METRICS_TOKEN": self.metrics_token}
        if mode == "remote":
            gateway = self.start_routes(env, models)
        else:
            gateway = self.resources.enter_context(service("gateway", env, self.directory))
        wire = (br'{"model":"shadow","stream":true,"messages":[{"role":"user","content":"failover"}],'
                br'"metadata":{"model":"nested","stream":"true"},"\u006dodel":"public-chat","stream":false}')
        request = json.loads(wire)
        backup.json_reply = 200, {"id": "reply-from-b", "model": "relay-b", "usage": USAGE}
        self.upstream.stream.force_sse_status = 200
        self.upstream.stream.allow_first.clear()
        try:
            with post(gateway, "/gateway/v1/chat/completions", wire, CALLER_CONTEXT) as response:
                self.assertEqual(response.status, 200)
                self.assertEqual(response.headers.get_content_type(), "application/json")
                self.assertIsNone(response.headers.get("X-Gateway-Failover"))
                self.assertIsNone(response.headers.get("X-Attempt-Id"))
                self.assertEqual(json.load(response), {**backup.json_reply[1], "model": "public-chat"})
                request_id = response.headers["X-Request-Id"]
        finally:
            self.upstream.stream.allow_first.set()
        self.assertTrue(self.upstream.stream.peer_closed.wait(2))
        def check_a(sent):
            return self.check_upstream_call(self.upstream.calls.get(timeout=1), sent, "relay-a", self.key_a, custom_headers=a_headers)

        def check_b(sent):
            return self.check_upstream_call(backup.calls.get(timeout=1), sent, "relay-b", self.key_b, custom_headers=b_headers)

        a_id, _ = check_a(request)
        b_id, _ = check_b(request)
        self.check_failover_records(request_id, a_id, b_id)

        backup.json_reply = None
        backup.stream.force_sse_status = 200
        default_request = {k: v for k, v in request.items() if k != "stream"}
        with post(gateway, "/gateway/v1/chat/completions", default_request) as response:
            self.assertEqual(response.status, 502)
            self.assertEqual(json.load(response)["error"]["type"], "upstream_error")
            self.assertIsNone(response.headers.get("X-Gateway-Failover"))
        check_a(default_request)
        check_b(default_request)

        # A native 502 is a provider response and retains its status and body.
        self.upstream.json_reply = 502, {"error": {"message": "native gateway error"}}
        with post(gateway, "/gateway/v1/chat/completions", request) as response:
            self.assertEqual(response.status, 502)
            self.assertEqual(json.load(response), self.upstream.json_reply[1])
        check_a(request)

        # The first site is allowed to retry 429/503. Only a complete rejection permits another POST.
        self.upstream.truncated_error = 503
        with post(gateway, "/gateway/v1/chat/completions", request) as response:
            self.assertEqual(response.status, 502)
            self.assertIsNone(response.headers.get("X-Gateway-Failover"))
            response.read()
        check_a(request)
        self.assertTrue(backup.calls.empty())
        self.upstream.truncated_error = None
        backup.stream.force_sse_status = None
        backup.stream.allow_usage.set()
        for status, stream in ((429, False), (503, True)):
            wait_for_channels(self, gateway)
            self.upstream.json_reply = status, {"error": {"message": "provider busy"}}
            sent = {**request, "stream": stream}
            with post(gateway, "/gateway/v1/chat/completions", sent) as response:
                self.assertEqual(response.status, 200)
                self.assertIsNone(response.headers.get("X-Gateway-Failover"))
                if stream:
                    self.first_chat_frame(response, "public-chat")
                    self.assertIn(b"[DONE]", response.read())
                else:
                    self.assertEqual(json.load(response)["model"], "public-chat")
            check_a(sent)
            check_b(sent)
            self.assertTrue(self.upstream.calls.empty() and backup.calls.empty())

        first = {"id": UPSTREAM_ID, "model": "relay-a", "choices": [{"index": 0, "delta": {"content": "first token"}}]}
        error = {"error": {"message": "stream interrupted"}}
        frames = [f"data: {json.dumps(event)}\r\n\r\n".encode() for event in (first, error)]
        self.upstream.native_stream = frames[0], frames[1:]
        self.upstream.stream.allow_usage.set()
        streaming = {**request, "stream": True}
        with post(gateway, "/gateway/v1/chat/completions", streaming) as response:
            self.first_chat_frame(response, "public-chat")
            self.assertEqual(json.loads(next(sse_data(response))), error)
        check_a(streaming)
        self.assertTrue(self.upstream.calls.empty() and backup.calls.empty())

    def check_failover_records(self, request_id, a_id, b_id):
        until = time.monotonic() + 3
        while True:
            events = [e for e in jsonl_rows(Path(self.directory) / "logs", "billing")
                      if e["requestId"] == request_id and e["event"] == "attempt_finished"]
            if len(events) >= 2 or time.monotonic() >= until:
                break
            time.sleep(0.04)
        self.assertEqual(len(events), 2)
        a, b = sorted(events, key=lambda e: e["endpointId"])
        self.assertEqual((a["endpointId"], a["reason"], a["providerRequestId"]), ("relay-a", "unexpected_event_stream", a_id))
        self.assertIsNone(a["reconciliation"]["totalTokens"])
        self.assertEqual((b["endpointId"], b["reason"], b["providerRequestId"]), ("relay-b", "complete", b_id))
        self.assertEqual(b["reconciliation"]["cacheHitTokens"], USAGE["prompt_cache_hit_tokens"])
        self.assertNotEqual(a["attemptId"], b["attemptId"])

    def check_json_route(self, gateway, api, public, endpoint, model, wire, key, *, provider, provider_endpoint_id=None):
        reported = "provider-revision-17"
        text = f'The literal "model" field contains {reported}'
        if api == "chat/completions":
            request = {"messages": [{"role": "user", "content": text}], "metadata": {"model": public}}
            raw = {"id": UPSTREAM_ID, "object": "chat.completion", "model": reported, "usage": USAGE,
                   "choices": [{"index": 0, "message": {"role": "assistant", "content": text},
                                "logprobs": {"model": reported}}]}
            counts = FULL_ACCOUNT
        else:
            request = native_request(api, text)
            raw = {**native_reply(api, text), "model": reported}
            counts = NATIVE_ACCOUNT[api]
        request["model"] = public
        options = {"anthropic-version": "2023-06-01", "anthropic-beta": "fixture-first,fixture-second"}
        self.upstream.json_reply = 200, raw
        headers = {**CALLER_CONTEXT, **options}
        with post(gateway, f"/gateway/v1/{api}", request, headers) as response:
            self.assertEqual(response.status, 200)
            self.assertEqual(json.load(response), {**raw, "model": public})
            request_id = response.headers["X-Request-Id"]
        self.check_upstream_call(self.upstream.calls.get(timeout=1), request, wire, key, api, options)
        self.assertTrue(self.upstream.calls.empty(), "another POST reached this provider")
        self.expect_usage(request_id, "json_attempt_usage", "complete", raw["usage"],
                          {**counts, "publicModel": public, "providerEndpointId": provider_endpoint_id, "outboundModel": wire,
                           "reportedModel": reported}, model=model, endpoint=endpoint, provider=provider,
                          upstream_id=raw["id"])

    @share_cluster
    def test_default_flash_and_pro_on_each_native_api(self):
        gateway = self.start_routes({"DEEPSEEK_BASE_URL": self.base, "DEEPSEEK_API_KEY": self.key_a})
        flash = {"chat/completions": "ds-flash", "responses": "ds-flash", "messages": "ds-flash"}
        for api, flash_endpoint in flash.items():
            for public, endpoint in (("deepseek-flash", flash_endpoint), ("deepseek-v4-pro", "ds-pro")):
                with self.subTest(api=api, public=public):
                    self.check_json_route(gateway, api, public, endpoint, public, public, self.key_a,
                                          provider="deepseek-official")

    def test_two_public_aliases_share_provider_endpoint_and_keep_per_request_model(self):
        wire = "ep-example-a"
        alias = "team/闪电+%2F"
        primary_endpoint = "region/主+%2F"
        provider = {"id": "example-region", "base-url": self.base,
                    "protocols": [{"id": "openai-chat", "usage-format": "deepseek"}, {"id": "openai-responses"},
                                  {"id": "anthropic-messages", "base-url": self.base + "/anthropic"}],
                    "endpoints": [{"id": primary_endpoint, "model": "vendor-pro", "provider-endpoint-id": wire,
                                   "api-key-env": "SMOKE_REGION_A_KEY"},
                                  {"id": "region-flash", "model": "vendor-flash", "protocols": ["openai-chat", "anthropic-messages"],
                                   "api-key-env": "SMOKE_REGION_B_KEY"}]}
        models = [{"name": name, "chat-endpoint": route, "responses-endpoint": route, "messages-endpoint": route}
                  for name, route in (("pro-primary", primary_endpoint), (alias, primary_endpoint),
                                      ("other-key", "region-flash"))]
        configured = json.dumps({"protocol": {"providers": [provider]}})
        gateway = self.start_routes({"SPRING_APPLICATION_JSON": configured, "SMOKE_REGION_A_KEY": self.key_a,
                                     "SMOKE_RETIRED_MODEL": "deepseek-flash",
                                     "SMOKE_REGION_B_KEY": self.key_b}, models)
        with post(gateway, "/gateway/v1/responses", {"model": "ungranted", "input": "outside team"}) as response:
            self.assertEqual(response.status, 403)
        with post(gateway, "/gateway/v1/responses", {"model": "deepseek-flash", "input": "unpublished default"}) as response:
            self.assertEqual(response.status, 404)
        self.assertTrue(self.upstream.calls.empty(), "a default model remained published alongside the configured list")
        routes = (
            (alias, primary_endpoint, "vendor-pro", wire, self.key_a),
            ("other-key", "region-flash", "vendor-flash", "vendor-flash", self.key_b),
        )
        for api, (public, endpoint, model, upstream, key) in product(("chat/completions", *NATIVE_PATHS), routes):
            with self.subTest(api=api, public=public):
                if api == "responses" and model == "vendor-flash":
                    request = {**native_request(api, "model does not expose Responses"), "model": public}
                    with post(gateway, "/gateway/v1/responses", request) as response:
                        self.assertEqual(response.status, 404)
                    self.assertTrue(self.upstream.calls.empty(), "model protocol restriction was ignored")
                    continue
                self.check_json_route(
                    gateway, api, public, endpoint, model, upstream, key,
                    provider=provider["id"], provider_endpoint_id=wire if upstream == wire else None,
                )

        self.upstream.json_reply = None
        self.upstream.reported_model = "region-provider-revision-17"
        # Keep both attempts open at once so a endpoint-scoped response alias would mix these streams.
        with ExitStack() as clients:
            clients.callback(self.upstream.stream.allow_usage.set)
            streams = []
            for public in ("pro-primary", alias):
                request = {"model": public, "stream": True, "messages": [{"role": "user", "content": public}]}
                client = clients.enter_context(ExitStack())
                response = client.enter_context(post(gateway, "/gateway/v1/chat/completions", request, CALLER_CONTEXT))
                request_id = self.first_chat_frame(response, public)
                self.check_upstream_call(self.upstream.calls.get(timeout=1), request, wire, self.key_a)
                streams.append((public, request_id, response, client))
            detached_id = streams[0][1]
            streams[0][3].close()
            detached_attempt = self.wait_protocol_record("sse_downstream_detached", detached_id, time.monotonic() + 6)
            self.upstream.stream.allow_usage.set()
            for public, request_id, response, _ in streams:
                if request_id != detached_id:
                    frames = sse_data(response)
                    last = json.loads(next(frames))
                    self.assertEqual((last["model"], last["usage"], list(frames)), (public, STREAM_USAGE, ["[DONE]"]))
                self.expect_usage(request_id, "sse_attempt_usage", "done", STREAM_USAGE,
                                  {**FULL_ACCOUNT, "publicModel": public, "providerId": provider["id"],
                                   "reportedModel": self.upstream.reported_model, "outboundModel": wire},
                                  model="vendor-pro", endpoint=primary_endpoint, provider=provider["id"],
                                  attempt_id=detached_attempt if request_id == detached_id else None)
        self.assertTrue(self.upstream.calls.empty(), "duplicate alias request")
        log = self.protocol_log.read_text(encoding="utf-8", errors="replace")
        self.assertTrue(all(key not in log for key in (self.key_a, self.key_b)), "upstream credential reached the log")


class GracefulShutdownSmoke(AttemptLogChecks):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.directory = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        self.upstream = self.stack.enter_context(fake_deepseek())
        self.protocol_log = self.directory / "protocol.log"
        self.gateway_log = self.directory / "gateway.log"
        self.accounted_requests = {}

    def start(self, module, *, grace, protocol_port=None):
        config = {"SPRING_LIFECYCLE_TIMEOUTPERSHUTDOWNPHASE": f"{grace}s"}
        if module == "protocol":
            config.update(DEEPSEEK_BASE_URL=f"http://{HOST}:{self.upstream.server_port}", DEEPSEEK_MODEL=VENDOR_MODEL,
                          DEEPSEEK_API_KEY="offline-" + secrets.token_hex(16),
                          LOGGING_LEVEL_ORG_ZOOWAY_PROTOCOL_LLM="DEBUG", LOGGING_LEVEL_ORG_ZOOWAY_PROTOCOL_HTTP="DEBUG")
        else:
            config.update(GATEWAY_PROTOCOL_MODE="remote", GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{protocol_port}",
                          GATEWAY_CHAT_MODEL=PUBLIC_MODEL, GATEWAY_REQUEST_TIMEOUT="30s",
                          LOGGING_LEVEL_ORG_ZOOWAY_GATEWAY_OBSERVABILITY="DEBUG")
        return self.stack.enter_context(service(module, config, self.directory, controlled_shutdown=True))

    def assert_rejecting(self, port, process, *, public):
        path = "/gateway/v1/chat/completions" if public else "/internal/chat/completions"
        headers = {"Content-Type": "application/json", "X-Request-Id": "drain-probe", "X-Attempt-Id": "probe",
                   "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 30000)}

        def rejected(model):
            with closing(http.client.HTTPConnection(HOST, port, timeout=0.4)) as connection:
                try:
                    connection.connect()
                except (ConnectionError, TimeoutError):
                    return True  # No new TCP connection; Windows can retry a refused loopback port.
                connection.sock.settimeout(2)
                try:
                    probe = {"model": model, "messages": [{"role": "user", "content": "drain probe"}]}
                    connection.request("POST", path, json.dumps(probe).encode(), fixture_headers(port, {**headers, "X-Gateway-Endpoint-Id": model}))
                    with connection.getresponse() as response:
                        response.read()
                        return response.status == 503
                except ConnectionError:
                    return True

        # An invalid model lets us wait for admission to close without creating a billable attempt.
        until = time.monotonic() + 4
        while not rejected("unknown-drain-probe"):
            self.assertLess(time.monotonic(), until, "service still accepted connections during drain")
            time.sleep(0.03)
        self.assertIsNone(process.poll(), "service exited before draining the held request")
        self.assertTrue(rejected(PUBLIC_MODEL if public else "ds-flash"), "valid POST admitted during drain")

    def check_final(self, request_id, event, reason, usage, counts, *, public=False, **options):
        attempt_id = self.expect_usage(request_id, event, reason, usage, counts, **options)
        ids = f"requestId={request_id} attemptId={attempt_id}"
        log = self.protocol_log.read_text(encoding="utf-8", errors="replace")
        check_log_context(log, ids, [f"Protocol response finished {ids} "])
        self.assertEqual(sum(len(attempt_records(log, name, request_id)) for name in
                             ("json_attempt_usage", "sse_attempt_usage")), 1)
        directory = self.directory / "logs" / "protocol"
        for stream, terminal in (("billing", "attempt_finished"), ("trace", "upstream_attempt_finished")):
            rows = [r for r in jsonl_rows(directory, stream) if r["requestId"] == request_id and r["event"] == terminal]
            self.assertEqual(len(rows), 1, f"missing or repeated {stream} terminal after shutdown")
            self.assertEqual((rows[0]["attemptId"], rows[0]["reason"]), (attempt_id, reason))
            self.assertEqual(rows[0]["reconciliation"]["status"], counts["status"])
            if stream == "trace":
                self.assertEqual(rows[0]["usage"], usage)
        if event == "sse_attempt_usage":
            rows = [r for r in jsonl_rows(directory, "inference") if r["requestId"] == request_id and r["event"] == "sse_answer"]
            self.assertEqual(1, len(rows), "missing or repeated semantic answer after graceful stop")
            answer = json.loads(base64.b64decode(rows[0]["body"]))
            self.assertTrue(answer["final"])
            self.assertEqual((reason, usage, reason == "shutdown"), (answer["reason"], answer["usage"], answer["interrupted"]))
        if public:
            check_log_context(self.gateway_log.read_text(encoding="utf-8", errors="replace"), ids,
                              ["gateway_request_finished api=chat/completions"])

    @staticmethod
    def chat(port, text, *, stream=False):
        body = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": text}], "stream": stream}
        return post(port, "/gateway/v1/chat/completions", body)

    def start_unfinished_json(self):
        closed = threading.Event()
        # Even a complete usage field is provisional if the JSON document never finishes.
        self.upstream.unfinished_json = ((json.dumps({"id": UPSTREAM_ID, "usage": USAGE})[:-1] + ',"choices":[').encode(),
                                         closed)
        return closed

    @staticmethod
    def json_response(call):
        try:
            with call as response:
                return response.status, response.getheader("X-Request-Id"), response.read()
        except (ConnectionError, http.client.IncompleteRead):
            # A forced stop may close HTTP/1.1 before it can send an error response.
            return None, None, b""

    def test_both_services_drain_attached_json_sse_and_detached_usage(self):
        protocol, protocol_process = self.start("protocol", grace=14)
        gateway, gateway_process = self.start("gateway", grace=14, protocol_port=protocol)
        attached, detached = self.upstream.stream, StreamGate()
        with ExitStack() as clients:
            workers = clients.enter_context(ThreadPoolExecutor(max_workers=1))
            self.upstream.allow_json.clear()
            clients.callback(self.upstream.allow_json.set)
            clients.callback(attached.allow_usage.set)
            clients.callback(detached.allow_usage.set)
            ordinary = workers.submit(self.json_response, self.chat(gateway, "drain-json"))
            self.assertEqual(self.upstream.calls.get(timeout=5)[1]["messages"][0]["content"], "drain-json")
            response = clients.enter_context(self.chat(gateway, "drain-attached", stream=True))
            attached_id = self.first_chat_frame(response)
            self.assertEqual(self.upstream.calls.get(timeout=3)[1]["messages"][0]["content"], "drain-attached")
            self.upstream.stream = detached
            with self.chat(gateway, "drain-detached", stream=True) as cancelled:
                detached_id = self.first_chat_frame(cancelled)
            self.assertEqual(self.upstream.calls.get(timeout=3)[1]["messages"][0]["content"], "drain-detached")
            self.wait_protocol_record("sse_downstream_detached", detached_id, time.monotonic() + 4)

            gateway_process.stdin.close()
            protocol_process.stdin.close()
            self.assert_rejecting(gateway, gateway_process, public=True)
            self.assert_rejecting(protocol, protocol_process, public=False)
            self.upstream.allow_json.set()
            attached.allow_usage.set()
            status, ordinary_id, body = ordinary.result(timeout=5)
            self.assertEqual((status, json.loads(body)["usage"]), (200, USAGE))
            last, done = list(sse_data(response))
            self.assertEqual((json.loads(last)["usage"], done), (STREAM_USAGE, "[DONE]"))
            # With the Gateway gone, only the detached provider POST can keep this Protocol alive.
            self.assertEqual(gateway_process.wait(timeout=8), 0)
            self.assertFalse(self.protocol_records("sse_attempt_usage", detached_id))
            self.assertFalse(detached.peer_closed.is_set(), "detached upstream closed before it could report usage")
            self.assertIsNone(protocol_process.poll())
            detached.allow_usage.set()

        self.assertEqual(protocol_process.wait(timeout=10), 0)
        self.check_final(ordinary_id, "json_attempt_usage", "complete", USAGE, FULL_ACCOUNT, public=True)
        for request_id in (attached_id, detached_id):
            self.check_final(request_id, "sse_attempt_usage", "done", STREAM_USAGE, FULL_ACCOUNT, public=True)
        self.assertTrue(self.upstream.calls.empty(), "a rejected request or replay reached the upstream")

    def test_protocol_forces_detached_sse_and_unfinished_json_after_grace(self):
        grace = 4
        protocol, process = self.start("protocol", grace=grace)
        json_closed = self.start_unfinished_json()
        self.upstream.native_stream = native_frames("messages", "message_stop")
        with ThreadPoolExecutor(max_workers=1) as workers:
            call = post_endpoint(protocol, "ds-flash", {"messages": [{"role": "user", "content": "drain"}]},
                                   "shutdown-json")
            ordinary = workers.submit(self.json_response, call)
            self.assertEqual(self.upstream.calls.get(timeout=5)[0], "/chat/completions")
            with post_endpoint(protocol, "ds-flash", native_request("messages", "shutdown", stream=True),
                                 "shutdown-sse", path="/internal/messages") as response:
                self.assertEqual(response.status, 200)
                first = json.loads(next(sse_data(response)))
                partial = {**NATIVE_USAGE["messages"], "output_tokens": 1}
                self.assertEqual(first["message"]["usage"], partial)
            self.assertEqual(self.upstream.calls.get(timeout=3)[0], NATIVE_PATHS["messages"])
            self.wait_protocol_record("sse_downstream_detached", "shutdown-sse", time.monotonic() + 4)

            start = time.monotonic()
            process.stdin.close()
            self.assert_rejecting(protocol, process, public=False)
            self.assertFalse(json_closed.is_set())
            self.assertFalse(self.upstream.stream.peer_closed.is_set())
            self.assertTrue(json_closed.wait(grace + 3), "Protocol left the unfinished JSON connection open")
            self.assertGreaterEqual(time.monotonic() - start, grace - 0.3)
            self.assertTrue(self.upstream.stream.peer_closed.wait(2), "Protocol left the detached SSE connection open")
            self.assertIn(ordinary.result(timeout=3)[0], (503, None))

        self.assertEqual(process.wait(timeout=8), 0)
        self.check_final("shutdown-json", "json_attempt_usage", "shutdown", None, UNKNOWN_ACCOUNT,
                         attempt_id="dispatch-attempt", upstream_id=None)
        self.check_final("shutdown-sse", "sse_attempt_usage", "shutdown", partial,
                         {**NATIVE_ACCOUNT["messages"], "status": "incomplete", "outputTokens": 1, "totalTokens": 25},
                         attempt_id="dispatch-attempt", upstream_id=NATIVE_IDS["messages"], endpoint="ds-flash")
        self.assertTrue(self.upstream.calls.empty(), "Protocol repeated a POST during shutdown")

    def test_gateway_forces_unfinished_http_after_grace(self):
        grace = 4
        protocol, protocol_process = self.start("protocol", grace=grace)
        gateway, process = self.start("gateway", grace=grace, protocol_port=protocol)
        closed = self.start_unfinished_json()
        with ThreadPoolExecutor(max_workers=1) as workers:
            ordinary = workers.submit(self.json_response, self.chat(gateway, "gateway-force"))
            self.assertEqual(self.upstream.calls.get(timeout=5)[1]["messages"][0]["content"], "gateway-force")
            start = time.monotonic()
            process.stdin.close()
            self.assert_rejecting(gateway, process, public=True)
            self.assertTrue(closed.wait(grace + 3), "Gateway did not cancel its Protocol request")
            self.assertGreaterEqual(time.monotonic() - start, grace - 0.3)
            self.assertIn(ordinary.result(timeout=3)[0], (503, None))

        self.assertEqual(process.wait(timeout=8), 0)
        protocol_process.stdin.close()
        self.assertEqual(protocol_process.wait(timeout=8), 0)
        # The public caller can lose the response headers. Correlate the two stopped JVMs from their logs.
        log = self.protocol_log.read_text(encoding="utf-8", errors="replace")
        request_ids = [line.split("attempt_started requestId=", 1)[1].split(" ", 1)[0] for line in log.splitlines()
                       if "attempt_started requestId=" in line]
        self.assertEqual(len(request_ids), 1)
        self.check_final(request_ids[0], "json_attempt_usage", "cancelled", None, UNKNOWN_ACCOUNT,
                         public=True, upstream_id=None)
        self.assertTrue(self.upstream.calls.empty(), "Gateway repeated an unfinished POST during shutdown")


if __name__ == "__main__":
    unittest.main(verbosity=2, testLoader=SharedLast())
