"""Disposable native PostgreSQL for the write benchmarks; all data and logs belong to the run."""
import os
import secrets
import subprocess
from contextlib import contextmanager

from control_modes_smoke import unused_port


@contextmanager
def native_database(root, bin_dir, *, shared_buffers_mb=None):
    root = root.resolve()
    data, sockets, log = root / "pgdata", root / "pgsocket", root / "postgres.log"
    sockets.mkdir(mode=0o700)
    port, password = unused_port(), secrets.token_urlsafe(32)
    env = dict(os.environ, LC_ALL="C", TZ="UTC")
    def run(program, *args, input=None):
        return subprocess.check_output([str(bin_dir / program), *map(str, args)], env=env,
                                       input=input, encoding="utf-8", timeout=120).strip()
    run("initdb", "-D", data, "-U", "postgres", "--locale=C", "--encoding=UTF8", "--auth-local=trust",
        "--auth-host=scram-sha-256", "--pwfile=/dev/stdin", input=password + "\n")
    # The server reads this run's own config; port, socket and data path never point at a shared database.
    with (data / "postgresql.conf").open("a") as out:
        out.write(f"\nport={port}\nlisten_addresses='127.0.0.1'\nunix_socket_directories='{sockets}'\n"
                  "shared_preload_libraries='pg_stat_statements'\ntrack_commit_timestamp=on\n"
                  "log_lock_waits=on\ndeadlock_timeout='5ms'\n")
        if shared_buffers_mb is not None:
            assert isinstance(shared_buffers_mb, int) and shared_buffers_mb > 0
            out.write(f"shared_buffers='{shared_buffers_mb}MB'\neffective_cache_size='{3*shared_buffers_mb}MB'\n"
                      "track_io_timing=on\n")
    run("pg_ctl", "-D", data, "-l", log, "-w", "start")
    def sql(statement, database="llm_gateway"):
        return run("psql", "-h", sockets, "-p", port, "-U", "postgres", "-d", database,
                   "-XAtq", "-v", "ON_ERROR_STOP=1", input=statement)
    try:
        sql("CREATE DATABASE llm_gateway", "postgres")
        yield ({"CONTROL_ACCOUNTS_JDBC_URL": f"jdbc:postgresql://127.0.0.1:{port}/llm_gateway",
                "CONTROL_ACCOUNTS_DB_USER": "postgres", "CONTROL_ACCOUNTS_DB_PASSWORD": password},
               sql, lambda: log.read_text(encoding="utf-8"))
    finally:
        run("pg_ctl", "-D", data, "-w", "-m", "fast", "stop")
