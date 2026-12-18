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
        rows.append(row)
    rows.sort(key=lambda r: (r["topology"], r["diagnostics"], r["transport"], r["tps"], r["seconds"], r["pgSystemId"]))
    return dict(schemaVersion=1, runs=rows)


def markdown(report):
    columns = ("topology", "diagnostics", "transport", "tps", "seconds", "successful", "httpByDeadlineTPS",
               "httpTailTPS", "ledgerTailTPS", "p95Ms", "p99Ms", "passed", "failedChecks")
    def cell(value):
        if isinstance(value, list):
            return ", ".join(value)
        if isinstance(value, float):
            return f"{value:.2f}"
        return "—" if value is None else str(value)
    lines = ["| " + " | ".join(columns) + " |", "| " + " | ".join("---" for _ in columns) + " |"]
    lines.extend("| " + " | ".join(cell(row[k]) for k in columns) + " |" for row in report["runs"])
    return "\n".join(lines)


def display(args):
    report = summarize(args.directories)
    if args.format in ("json", "both"):
        print(json.dumps(report, sort_keys=True, ensure_ascii=False, separators=(",", ":"), allow_nan=False))
    if args.format in ("markdown", "both"):
        print(markdown(report))
