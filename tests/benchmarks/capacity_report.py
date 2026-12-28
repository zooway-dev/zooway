"""Portable schema for comparing measured windows. Both renderers consume the same rows."""
import json


def summarize(paths):
    files = set()
    for path in paths:
        if path.is_file():
            files.add(path.resolve())
        elif (path / "result.json").is_file():
            files.add((path / "result.json").resolve())
        else:
            matches = list(path.rglob("result.json"))
            if not matches:
                raise ValueError(f"No result.json below {path}")
            files.update(file.resolve() for file in matches)
    rows = []
    for file in sorted(files):
        data = json.loads(file.read_bytes())
        if data.get("schemaVersion") != 1 or data.get("kind") != "run":
            raise ValueError(f"Unsupported capacity result: {file}")
        config, score = data["configuration"], data["stages"]["score"]
        row = {k: config[k] for k in ("topology", "diagnostics", "transport", "billingShards")}
        row.update({k: score[k] for k in ("tps", "seconds", "submitted", "successful", "httpByDeadlineTPS",
                                          "httpTailTPS", "ledgerTailTPS", "backlogGrowthFraction", "p95Ms", "p99Ms")})
        row.update(passed=data["passed"], failedChecks=sorted(k for k, v in data["checks"].items() if not v),
                   pgSystemId=data["pgSystemId"], artifactSha256=config["artifacts"])
        if "workload" in config:
            row.update(workload=config["workload"], jdk25=config["jdk25"], environment=config["environment"],
                       aotSha256={role: proof["sha256"] for role, proof in data["aot"].items()})
            row.update({k: data[k] for k in ("warmup", "workers", "inflight", "pgVersion")})
            row.update({k: score[k] for k in ("startUnix", "upstream", "percentiles", "resources", "gc", "errors")})
        rows.append(row)
    # Keep ABBA order even when the inputs point to several unordered parent directories.
    rows.sort(key=lambda r: (r.get("startUnix", 0), r["topology"], r["diagnostics"], r["transport"],
                             r["tps"], r["seconds"], r["pgSystemId"]))
    return dict(schemaVersion=1, runs=rows)


def markdown(report):
    columns = ("topology", "diagnostics", "transport", "tps", "seconds", "successful", "httpByDeadlineTPS",
               "httpTailTPS", "ledgerTailTPS", "p95Ms", "p99Ms", "passed", "failedChecks")
    rows = report["runs"]
    if any("workload" in row for row in rows):
        fields = ("queueMs", "sentMs", "headersMs", "ttftMs", "bodyMs", "bodyBytes")
        labels = tuple(field + " P50/95/99" for field in fields)
        columns = ("workload", *columns[:-2], *labels, "passed", "failedChecks")
        rows = [dict(row, workload=row.get("workload", "legacy-sse"),
                     **{label: triplet(row.get("percentiles", {}).get(field)) for label, field in zip(labels, fields)})
                for row in rows]
    def cell(value):
        if isinstance(value, list):
            return ", ".join(value)
        if isinstance(value, float):
            return f"{value:.2f}"
        return "—" if value is None else str(value)
    lines = ["| " + " | ".join(columns) + " |", "| " + " | ".join("---" for _ in columns) + " |"]
    lines.extend("| " + " | ".join(cell(row[k]) for k in columns) + " |" for row in rows)
    return "\n".join(lines)


def triplet(distribution):
    if not distribution or distribution["p50"] is None:
        return "—"
    return " / ".join(str(distribution[p]) for p in ("p50", "p95", "p99"))


def display(args):
    report = summarize(args.directories)
    if args.format in ("json", "both"):
        print(json.dumps(report, sort_keys=True, ensure_ascii=False, separators=(",", ":"), allow_nan=False))
    if args.format in ("markdown", "both"):
        print(markdown(report))
