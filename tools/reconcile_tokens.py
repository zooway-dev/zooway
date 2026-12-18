"""Compare one provider's Protocol logs for a billing period with its independently reported token counts."""

import argparse
import hashlib
import json
from pathlib import Path


BUCKETS = ("cacheHitTokens", "cacheMissTokens", "outputTokens")
DEFAULT_PROVIDER = "deepseek-official"
EVENTS = ("attempt_started", "json_attempt_usage", "sse_attempt_usage")


def token_end(line, start):
    while start < len(line) and not line[start].isspace():
        start += 1
    return start


def parse_event(line):
    request_marker = " requestId="
    attempt_marker = " attemptId="
    cursor = 0
    # A log prefix or MDC may contain its own requestId before the actual event.
    while (marker := line.find(request_marker, cursor)) != -1:
        cursor = marker + len(request_marker)
        event = next((name for name in EVENTS if line.endswith(name, 0, marker)), None)
        if event is None:
            continue
        event_start = marker - len(event)
        if event_start and (line[event_start - 1].isalnum() or line[event_start - 1] == "_"):
            continue
        end_request = token_end(line, cursor)
        if cursor == end_request or not line.startswith(attempt_marker, end_request):
            cursor = end_request
            continue
        start_attempt = end_request + len(attempt_marker)
        end_attempt = token_end(line, start_attempt)
        if start_attempt != end_attempt:
            end_line = len(line) - 1 if line.endswith("\n") else len(line)
            return event, line[cursor:end_request], line[start_attempt:end_attempt], line[end_attempt:end_line]
        cursor = start_attempt
    return None


def start_provider(fields):
    for field in fields.split():
        if field.startswith("providerId=") and field != "providerId=":
            return field.removeprefix("providerId=")
    return None


def terminal(event, fields, provider_id=DEFAULT_PROVIDER):
    reason, _, details = fields.strip().partition(" ")
    if not reason.startswith("reason="):
        raise ValueError("missing completion reason")
    if not details.startswith("reconciliation="):
        raise ValueError("invalid terminal event")
    payload = details.removeprefix("reconciliation=")
    record, end = json.JSONDecoder().raw_decode(payload)
    if not matches_provider(record, provider_id):
        return None
    if not payload.startswith(" usage=", end):
        raise ValueError("incomplete terminal event")
    raw = json.loads(payload[end + len(" usage="):])
    return terminal_observation(event, reason.removeprefix("reason="), record, raw)


def matches_provider(record, provider_id):
    if not isinstance(record, dict):
        raise ValueError("invalid reconciliation object")
    provider = record.get("providerId")
    if not isinstance(provider, str) or not provider.strip():
        raise ValueError("invalid reconciliation provider")
    return provider == provider_id


def terminal_observation(event, reason, record, raw):
    status = record.get("status")
    if status not in ("consistent", "incomplete", "inconsistent", "unknown"):
        raise ValueError("invalid token status")
    counts = tuple(record.get(key) for key in BUCKETS)
    if status == "consistent":
        if not isinstance(raw, dict) or any(type(count) is not int or count < 0 for count in counts):
            raise ValueError("missing usage evidence or invalid reconciled count")
    # Keep only a digest of the evidence per attempt when reading overlapping Pod logs.
    evidence = json.dumps([event, reason, record, raw], sort_keys=True, separators=(",", ":")).encode()
    return status, counts, hashlib.sha256(evidence).digest()


def jsonl_observation(line, provider_id):
    row = json.loads(line)
    if not isinstance(row, dict) or row.get("service") != "protocol":
        return None
    event = row.get("event")
    if event not in ("upstream_attempt_started", "upstream_attempt_finished"):
        return None
    version = row.get("schemaVersion")
    if type(version) is not int or version != 2:
        raise ValueError("unsupported Protocol trace schemaVersion (expected 2)")
    provider = row.get("providerId")
    if not isinstance(provider, str) or not provider.strip():
        raise ValueError("missing provider on Protocol trace event")
    if provider != provider_id:
        return None
    key = row.get("requestId"), row.get("attemptId")
    if not all(isinstance(part, str) and part for part in key):
        raise ValueError("invalid Protocol trace attempt identity")
    if event == "upstream_attempt_started":
        return key, None
    if not isinstance(row.get("streaming"), bool) or not isinstance(row.get("reason"), str) or "usage" not in row:
        raise ValueError("incomplete upstream_attempt_finished")
    event = "sse_attempt_usage" if row["streaming"] else "json_attempt_usage"
    record = row.get("reconciliation")
    if not matches_provider(record, provider_id):
        raise ValueError("conflicting provider in trace and reconciliation")
    return key, terminal_observation(event, row["reason"], record, row["usage"])


def console_observation(line, provider_id):
    parsed = parse_event(line)
    if parsed is None:
        return None
    event, request_id, attempt_id, fields = parsed
    key = (request_id, attempt_id)
    if event == "attempt_started":
        provider = start_provider(fields)
        if not provider:
            raise ValueError("missing provider on attempt_started")
        return (key, None) if provider == provider_id else None
    observation = terminal(event, fields, provider_id)
    return (key, observation) if observation is not None else None


def log_lines(path):
    stream, _, segment = path.stem.partition(".")
    received = (path.suffix == ".jsonl" and path.parent.name.startswith("http-") and
                stream in ("trace", "billing") and len(segment) == 64 and
                all(char in "0123456789abcdef" for char in segment))
    if not received:
        with path.open(encoding="utf-8-sig") as source:
            yield from source
        return

    # Control may be midway through an append. An atomic .offset file publishes the durable prefix.
    try:
        with path.with_suffix(".offset").open("rb") as checkpoint:
            value = checkpoint.read(21)
    except FileNotFoundError:
        if path.stat().st_size == 0:
            return
        raise
    if len(value) > 20 or not value.endswith(b"\n") or not value[:-1].isdigit():
        raise ValueError(f"{path}: invalid committed offset")
    remaining = int(value)
    with path.open("rb") as source:
        if remaining > source.seek(0, 2):
            raise ValueError(f"{path}: committed segment was truncated")
        source.seek(0)
        while remaining:
            line = source.readline(remaining)
            if not line:
                raise ValueError(f"{path}: committed segment was truncated")
            remaining -= len(line)
            if line.endswith(b"\n"):
                yield line.decode("utf-8")


def reconcile(paths, provider, provider_id=DEFAULT_PROVIDER):
    starts = set()
    records = {}
    conflicts = set()
    for path in paths:
        parse = jsonl_observation if path.suffix.lower() == ".jsonl" else console_observation
        for number, line in enumerate(log_lines(path), 1):
            try:
                entry = parse(line, provider_id)
            except ValueError as error:
                raise ValueError(f"{path}:{number}: {error}") from error
            if entry is None:
                continue
            key, observation = entry
            if observation is None:
                starts.add(key)
            elif records.setdefault(key, observation) != observation:
                conflicts.add(key)

    local = dict.fromkeys(BUCKETS, 0)
    pending = []
    confirmed = 0
    for request_id, attempt_id in sorted(starts | records.keys()):
        key = (request_id, attempt_id)
        if key in conflicts:
            status = "conflicting_records"
        elif key not in records:
            status = "missing_terminal"
        else:
            status, counts, _ = records[key]
            if status == "consistent":
                for bucket, count in zip(BUCKETS, counts):
                    local[bucket] += count
                confirmed += 1
                continue
        pending.append({"requestId": request_id, "attemptId": attempt_id, "status": status})

    delta = {bucket: local[bucket] - provider[bucket] for bucket in BUCKETS}
    if pending:
        status = "pending"
    elif not confirmed:
        status = "no_records"
    else:
        status = "mismatch" if any(delta.values()) else "matched"
    return {"status": status, "providerId": provider_id, "confirmedAttempts": confirmed, "localConfirmed": local,
            "provider": provider, "difference": delta, "pendingAttempts": pending}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", nargs="+", type=Path, help="Protocol trace JSONL files or console logs for the selected scope")
    parser.add_argument("--provider", metavar="ID", default=DEFAULT_PROVIDER, help="provider ID to reconcile (default: deepseek-official)")
    parser.add_argument("--cache-hit", required=True, type=int, help="provider's cache-hit input tokens")
    parser.add_argument("--cache-miss", required=True, type=int, help="provider's cache-miss input tokens")
    parser.add_argument("--output", required=True, type=int, help="provider's output tokens")
    args = parser.parse_args()
    provider = dict(zip(BUCKETS, (args.cache_hit, args.cache_miss, args.output)))
    if any(count < 0 for count in provider.values()):
        parser.error("provider counts must be nonnegative")
    try:
        report = reconcile(args.logs, provider, args.provider)
    except (OSError, ValueError) as error:
        parser.exit(2, f"{error}\n")
    print(json.dumps(report, indent=2))
    return 0 if report["status"] == "matched" else 1


if __name__ == "__main__":
    raise SystemExit(main())
