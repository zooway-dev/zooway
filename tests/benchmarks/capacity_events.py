"""Validate the fixed comparison replies and locate the first complete, nonempty SSE text event."""
import json

from benchmarks.capacity_conversation import MODEL, TEXT, USAGE


def require(valid, reason):
    if not valid:
        raise ValueError(reason)


def message_counts(value):
    return (value.get("input_tokens") == 20 and value.get("cache_read_input_tokens") == 80
            and value.get("cache_creation_input_tokens", 0) == 0 and value.get("output_tokens") == 12)


def check_json(data, messages):
    body = json.loads(data)
    require(body["model"] == MODEL and body["id"], "response_model_or_id")
    if messages:
        require(body["type"] == "message" and body["role"] == "assistant" and body["stop_reason"] == "end_turn"
                and body["content"] == [{"type": "text", "text": TEXT}] and message_counts(body["usage"]),
                "invalid_messages_json")
    else:
        choice = {"index": 0, "message": {"role": "assistant", "content": TEXT}, "finish_reason": "stop"}
        require(body["object"] == "chat.completion" and body["choices"] == [choice] and body["usage"] == USAGE,
                "invalid_chat_json")


def events(data, arrivals):
    # The clock on the read that completed the blank line also covers a split UTF-8 character,
    # a split event delimiter, or several events in one read. Decoding does not delay the EOF clock.
    offset = block = 0
    event, fields = b"", []
    for line in data.splitlines(keepends=True):
        offset += len(line)
        line = line.rstrip(b"\r\n")
        if line:
            name, _, value = line.partition(b":")
            if name == b"data":
                fields.append(value.removeprefix(b" "))
            elif name == b"event":
                event = value.strip()
            continue
        if fields:
            while arrivals[block][0] < offset:
                block += 1
            yield event, b"\n".join(fields), arrivals[block][1]
        event, fields = b"", []
    require(not fields and not event, "unfinished_event")


def chat_stream(frames):
    answer, first, ident = [], None, None
    stopped = usage = done = False
    for event, data, at in frames:
        require(not done and event in (b"", b"message"), "unexpected_chat_event")
        if data == b"[DONE]":
            require(usage, "missing_chat_usage")
            done = True
            continue
        row = json.loads(data)
        ident = ident or row["id"]
        require(ident and row["id"] == ident and row["model"] == MODEL and row["object"] == "chat.completion.chunk",
                "chat_stream_identity")
        if not row["choices"]:
            require(stopped and not usage and row["usage"] == USAGE, "invalid_chat_usage")
            usage = True
            continue
        choice, = row["choices"]
        delta = choice["delta"]
        require(not stopped and choice["index"] == 0 and delta.get("role", "assistant") == "assistant"
                and not delta.keys() - {"content", "role"}, "invalid_chat_delta")
        if delta.get("content"):
            first = at if first is None else first
            answer.append(delta["content"])
        if choice.get("finish_reason") is not None:
            require(choice["finish_reason"] == "stop", "invalid_chat_stop")
            stopped = True
    require(done and "".join(answer) == TEXT, "incomplete_chat_stream")
    return first


def messages_stream(frames):
    answer, first = [], None
    expected = "message_start"
    for event, data, at in frames:
        row = json.loads(data)
        kind = row["type"]
        require(expected and event == kind.encode(), "unexpected_messages_event")
        if kind == "ping":
            continue
        if expected == "content_block_delta" and kind == "content_block_stop" and first is not None:
            require(row["index"] == 0, "wrong_block_end")
            expected = "message_delta"
            continue
        require(kind == expected, "messages_event_order")
        if kind == "message_start":
            message = row["message"]
            require(message["id"] and message["model"] == MODEL and message["role"] == "assistant"
                    and message["type"] == "message" and not message["content"], "invalid_message_start")
            expected = "content_block_start"
        elif kind == "content_block_start":
            require(row["index"] == 0 and row["content_block"] == {"type": "text", "text": ""}, "invalid_block_start")
            expected = "content_block_delta"
        elif kind == "content_block_delta":
            delta = row["delta"]
            require(row["index"] == 0 and delta["type"] == "text_delta", "invalid_text_delta")
            if delta["text"]:
                first = at if first is None else first
                answer.append(delta["text"])
        elif kind == "message_delta":
            require(row["delta"]["stop_reason"] == "end_turn" and message_counts(row["usage"]), "invalid_messages_usage")
            expected = "message_stop"
        else:
            expected = None
    require(expected is None and "".join(answer) == TEXT, "incomplete_messages_stream")
    return first


def validate(workload, headers, data, arrivals):
    messages = workload.startswith("messages-")
    media = headers[b"content-type"].partition(b";")[0].strip().lower()
    if workload.endswith("-json"):
        require(media == b"application/json", "wrong_json_content_type")
        return check_json(data, messages)
    require(media == b"text/event-stream", "wrong_sse_content_type")
    frames = events(data, arrivals)
    return messages_stream(frames) if messages else chat_stream(frames)
