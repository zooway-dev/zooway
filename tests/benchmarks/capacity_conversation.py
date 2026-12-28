"""Opt-in Chat-only origin shared by native Chat and converted Messages latency trials."""
import json
import secrets
import uuid

from accounts_smoke import call
from chat_chain_smoke import HOST
from local_mode_smoke import wait_for
from performance_modes_upstream import frame


MODEL = "bench-dialog"
WIRE_MODEL = "bench-wire-chat"
TEXT = "x "
# This generic Chat endpoint reports cached input in the OpenAI details object.
# The legacy DeepSeek fixture uses provider-specific counters instead.
USAGE = {"prompt_tokens": 100, "prompt_tokens_details": {"cached_tokens": 80},
         "completion_tokens": 12, "completion_tokens_details": {"reasoning_tokens": 4}, "total_tokens": 112}


def configure(port, mock, admin):
    def put(path, body=None):
        call(port, "PUT", "/admin/" + path, admin, body, expect=204)

    chat, messages = "openai-chat", "anthropic-messages"
    put("catalog/vendors/benchmark", {"name": "Benchmark"})
    put("catalog/providers/bench-origin", {"name": "Bench", "baseUrl": f"http://{HOST}:{mock.server_port}/v1",
                                           "apiKeyEnv": "BENCH_ORIGIN_KEY"})
    put("catalog/models/" + MODEL, {"vendorId": "benchmark", "displayName": MODEL, "category": "chat",
                                    "contextWindow": 4096, "maxOutputTokens": 128})
    put("catalog/endpoints/bench-chat", {"modelId": MODEL, "providerId": "bench-origin", "upstreamModel": WIRE_MODEL,
                                        "protocols": [chat], "requestStreamUsage": True,
                                        "protocolConversions": {messages: chat}})
    put("catalog/publications/" + MODEL, {"modelId": MODEL, "endpoints": [{"endpointId": "bench-chat"}],
                                          "apiEndpoints": {chat: ["bench-chat"], messages: ["bench-chat"]}})
    login = {"login": "bench", "password": secrets.token_urlsafe(24)}
    user = call(port, "POST", "/admin/accounts/users", admin, login, expect=201)["id"]
    team = call(port, "POST", "/admin/accounts/teams", admin,
                {"name": "bench", "billingMode": "POSTPAID", "allowProtocolConversion": True}, expect=201)["id"]
    put(f"accounts/teams/{team}/members/{user}")
    put(f"accounts/teams/{team}/models", {"models": [MODEL]})
    session = call(port, "POST", "/portal/v1/api/account/login", body=login)["sessionToken"]
    issued = call(port, "POST", "/portal/v1/api/account/keys", session,
                  {"teamId": team, "name": "bench", "allowProtocolConversion": True,
                   "retryEnabled": False, "affinityEnabled": False}, expect=201)
    owner = call(port, "GET", "/admin/v1/api/accounts/keys/" + issued["id"] + "/owner", admin)
    assert owner["allowProtocolConversion"] and owner["teamAllowsProtocolConversion"] and owner["protocolConversionEffective"]

    def validation():
        return call(port, "GET", "/admin/catalog/endpoints/bench-chat", admin)["validationStatus"]

    wait_for(validation, lambda status: status == "passed", "Protocol approval for bench-chat")
    publication = call(port, "GET", "/admin/v1/api/catalog/publications/" + MODEL, admin)
    modes = {item["protocol"]: item["mode"] for item in publication["protocolSupport"]}
    assert modes == {chat: "native", messages: "converted"}, modes
    return team, issued["apiKey"]


def request(workload, ordinal):
    messages = workload.startswith("messages-")
    stream = workload.endswith("-sse")
    path = "/gateway/v1/messages" if messages else "/gateway/v1/chat/completions"
    payload = {"model": MODEL, "stream": stream, "max_tokens": 16,
               "messages": [{"role": "user", "content": f"probe/{ordinal:012d}"}]}
    if stream and not messages:
        payload["stream_options"] = {"include_usage": True}
    return path, payload


def chat_reply(stream):
    base = {"id": str(uuid.uuid4()), "model": WIRE_MODEL}
    if not stream:
        choice = {"index": 0, "message": {"role": "assistant", "content": TEXT}, "finish_reason": "stop"}
        body = json.dumps(dict(base, object="chat.completion", choices=[choice], usage=USAGE)).encode()
        return (b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                + str(len(body)).encode() + b"\r\n\r\n" + body)

    base["object"] = "chat.completion.chunk"

    def delta(content, finish=None):
        return frame(base, choices=[{"index": 0, "delta": content, "finish_reason": finish}])

    events = (delta({"role": "assistant"}), delta({"content": TEXT}), delta({}, "stop"),
              frame(base, choices=[], usage=USAGE), b"data: [DONE]\n\n")
    chunks = b"".join(f"{len(event):x}\r\n".encode() + event + b"\r\n" for event in events)
    return (b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n"
            + chunks + b"0\r\n\r\n")


class ChatOrigin:
    """The supplier's event loop owns this per-stage record. A retry cannot mask another missing call."""

    def __init__(self, workload):
        self.stream = workload.endswith("-sse")
        self.reset(0)

    def reset(self, expected):
        self.seen = bytearray(expected)
        self.calls = self.invalid = self.duplicates = self.wrong_route = 0

    def respond(self, first, body):
        self.calls += 1
        try:
            if first.split()[:2] != [b"POST", b"/v1/chat/completions"]:
                self.wrong_route += 1
                raise ValueError("wrong route")
            text = body["messages"][0]["content"]
            ordinal = int(text.removeprefix("probe/"))
            expected = {"model": WIRE_MODEL, "max_tokens": 16, "stream": self.stream,
                        "messages": [{"role": "user", "content": f"probe/{ordinal:012d}"}]}
            if self.stream:
                expected["stream_options"] = {"include_usage": True}
            if body != expected or body["stream"] is not self.stream or not 0 <= ordinal < len(self.seen):
                raise ValueError("wrong input")
            if self.seen[ordinal]:
                self.duplicates += 1
            self.seen[ordinal] = 1
        except (IndexError, AttributeError, KeyError, TypeError, ValueError):
            self.invalid += 1
            return b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n"
        return chat_reply(self.stream)

    def evidence(self):
        return dict(path="/v1/chat/completions", model=WIRE_MODEL, stream=self.stream, requests=self.calls,
                    unique=self.seen.count(1), duplicates=self.duplicates, invalid=self.invalid,
                    wrongRoute=self.wrong_route)


def one_per_call(evidence, expected):
    return (evidence["requests"] == evidence["unique"] == expected and
            evidence["duplicates"] == evidence["invalid"] == 0)
