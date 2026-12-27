"""Read the same ordered PostgreSQL migrations for DDL checks and SQL-only test fixtures."""
import hashlib
import json
from pathlib import Path
import subprocess

DIRECTORY = "control/src/main/resources/db/postgresql"
RELEASED = "tools/released_migrations.json"


def migration_sql(root: Path, base: str | None = None) -> str:
    frozen = json.loads((root / RELEASED).read_text(encoding="utf-8"))
    if not isinstance(frozen, dict) or "V1__init.sql" not in frozen:
        raise ValueError("Missing release checksum for V1__init.sql")
    if base:
        # The first commit adopting this guard predates the release manifest.
        tracked = subprocess.check_output(["git", "ls-tree", base, "--", RELEASED], cwd=root)
        if tracked:
            previous = json.loads(subprocess.check_output(["git", "show", f"{base}:{RELEASED}"], cwd=root))
            for name, checksum in previous.items():
                if frozen.get(name) != checksum:
                    raise ValueError(f"Released migration checksum may not be removed or changed: {name}")

    files = {}
    for path in (root / DIRECTORY).iterdir():
        prefix, _, label = path.stem.partition("__")
        number = prefix[1:]
        if (not path.is_file() or path.is_symlink() or path.suffix != ".sql" or not prefix.startswith("V")
                or not number.isascii() or not number.isdecimal() or number.startswith("0") or not label
                or not all(c.isascii() and (c.isalnum() or c == "_") for c in label)):
            raise ValueError(f"Expected a versioned V<number>__<description>.sql migration: {path.name}")
        version = int(number)
        if version in files:
            raise ValueError(f"Duplicate migration V{version}")
        files[version] = path
    if len(files) < 2 or sorted(files) != list(range(1, len(files) + 1)):
        raise ValueError("Migrations must be consecutive from V1 through at least V2")
    if not frozen.keys() <= {p.name for p in files.values()}:
        raise ValueError("Missing or renamed released migration")

    statements = []
    for version in sorted(files):
        path = files[version]
        data = path.read_bytes()
        if path.name in frozen and hashlib.sha256(data).hexdigest() != frozen[path.name]:
            raise ValueError(f"Released migration was modified: {path.name}")
        if not data.strip():
            raise ValueError(f"Empty migration: {path.name}")
        statements.append(data.decode("utf-8"))
    return "\n".join(statements)
