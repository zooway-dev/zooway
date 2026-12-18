"""Prometheus text exposition from each HTTP listener, including lazily registered series."""
import json
import threading
import time
from contextlib import contextmanager
from decimal import Decimal, InvalidOperation
from http.client import HTTPConnection


def labels(text, pos):
    values = {}
    while True:
        while pos < len(text) and text[pos].isspace():
            pos += 1
        if text[pos:pos+1] == "}":
            return tuple(sorted(values.items())), pos + 1
        end = text.find("=", pos)
        if end < 0:
            raise ValueError("Missing label assignment")
        key = text[pos:end].strip()
        pos = end + 1
        while pos < len(text) and text[pos].isspace():
            pos += 1
        if not key or key in values or text[pos:pos+1] != '"':
            raise ValueError("Invalid label or missing opening quote")
        pos += 1
        chars = []
        while pos < len(text) and text[pos] != '"':
            char = text[pos]
            pos += 1
            if char == "\\":
                escaped = text[pos:pos+1]
                if escaped not in ("n", '"', "\\"):
                    raise ValueError("Invalid label escape")
                char = "\n" if escaped == "n" else escaped
                pos += 1
            chars.append(char)
        if pos >= len(text):
            raise ValueError("Unterminated label")
        values[key] = "".join(chars)
        pos += 1
        while pos < len(text) and text[pos].isspace():
            pos += 1
        if text[pos:pos+1] == "}":
            return tuple(sorted(values.items())), pos + 1
        if text[pos:pos+1] != ",":
            raise ValueError("Expected label separator")
        pos += 1


def parse(page):
    samples = {}
    for line in page.splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        pos = next((i for i, char in enumerate(line) if char == "{" or char.isspace()), len(line))
        name, tags = line[:pos], ()
        if line[pos:pos+1] == "{":
            tags, pos = labels(line, pos + 1)
        fields = line[pos:].split()
        if not name or not fields or (name, tags) in samples:
            raise ValueError(f"Invalid or duplicate sample for {name}")
        samples[name, tags] = Decimal(fields[0])
    return samples


def number(value):
    if value is None:
        return None
    if not value.is_finite():
        return str(value)
    return int(value) if value == value.to_integral_value() else float(value)


def changes(before, after):
    result = []
    for name, tags in sorted(before.keys() | after.keys()):
        key = name, tags
        first, last = before.get(key), after.get(key)
        try:
            delta = None if last is None else last - (first if first is not None else 0)
        except InvalidOperation:
            delta = Decimal("NaN")
        result.append(dict(name=name, labels=dict(tags), before=number(first), final=number(last), delta=number(delta)))
    return result


def snapshot(directory, ports, token):
    directory.mkdir(parents=True)
    readings = {}
    for role, port in ports.items():
        conn = HTTPConnection("127.0.0.1", port, timeout=5)
        try:
            conn.request("GET", "/internal/metrics", headers={"Authorization": "Bearer " + token})
            response = conn.getresponse()
            if response.status != 200:
                raise RuntimeError(f"{role} metrics returned HTTP {response.status}")
            raw = response.read()
        finally:
            conn.close()
        (directory / (role + ".txt")).write_bytes(raw)
        readings[role] = parse(raw.decode("utf-8"))
    return readings


@contextmanager
def record(directory, ports, token, interval):
    before = snapshot(directory / "metrics-before", ports, token)
    stop = threading.Event()
    errors = []

    def sample():
        while not stop.wait(interval):
            try:
                snapshot(directory / "metrics-samples" / str(time.time_ns()), ports, token)
            except (OSError, ValueError, RuntimeError) as error:
                errors.append(str(error))

    thread = threading.Thread(target=sample) if interval else None
    if thread:
        thread.start()
    result = {}
    try:
        yield result
    finally:
        stop.set()
        if thread:
            thread.join()
        after = snapshot(directory / "metrics-after", ports, token)
        result.update({role: changes(before[role], after[role]) for role in ports})
        if errors:
            (directory / "metrics-sample-errors.json").write_text(json.dumps(errors), encoding="utf-8")
