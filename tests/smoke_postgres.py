"""One private PostgreSQL per opted-in TestCase class, one pristine database per cluster."""
from contextlib import ExitStack, contextmanager
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit
from zipfile import ZipFile

from accounts_smoke import postgres


def migrate(settings, root):
    # Use the actual boot JAR, even when no Maven repository or target/classes is present.
    source = Path(__file__).with_name("SmokeMigration.java")
    jar, = (p for p in (source.parents[1] / "control" / "target").glob("control-*.jar")
            if not p.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar")))
    url = urlsplit(settings["CONTROL_ACCOUNTS_JDBC_URL"].removeprefix("jdbc:"))
    if url.hostname != "127.0.0.1" or url.path != "/llm_gateway":
        raise ValueError("Only a new loopback PG fixture may be used as a template")
    env = {k: os.environ[k] for k in ("PATH", "JAVA_HOME", "SystemRoot", "TEMP", "TMP", "TMPDIR", "LANG")
           if k in os.environ}
    env["POSTGRES_PASSWORD"] = settings["CONTROL_ACCOUNTS_DB_PASSWORD"]
    java = str(Path(env["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in env else "java"
    processors = int(os.environ.get("SMOKE_JVM_PROCESSORS", "0"))
    options = [f"-XX:ActiveProcessorCount={processors}"] if processors > 0 else []
    with tempfile.TemporaryDirectory() as work, ZipFile(jar) as package:
        package.extractall(work, [n for n in package.namelist() if n.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/"))])
        classpath = os.pathsep.join(("BOOT-INF/classes", "BOOT-INF/lib/*"))
        with (root / "template.log").open("wb") as log:
            subprocess.run([java, *options, "-cp", classpath, str(source), str(url.port)], env=env, cwd=work,
                           stdout=log, stderr=subprocess.STDOUT, check=True, timeout=60)


class PostgresTemplate:
    def __init__(self):
        self.resources = ExitStack()

    def sql(self, statement, database="postgres"):
        _, container, docker = self.database
        return docker("exec", container, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                      "-d", database, "-c", statement)

    def start(self, disposable):
        self.database = self.resources.enter_context(postgres(retain_on_failure=lambda: self.root, disposable=disposable))
        migrate(self.database[0], self.root)
        # Fresh installs include the uninitialized operator and its diagnostic team and Key.
        clean = self.sql("""SELECT
            (SELECT count(*)=1 AND bool_and(NOT initialized) FROM operator_system_state)
            AND (SELECT count(*)=1 AND bool_and(password_hash='') FROM operator_account)
            AND (SELECT count(*)=1 AND bool_and(password_hash='') FROM account_user)
            AND (SELECT count(*)=1 FROM account_team)
            AND (SELECT count(*)=1 AND bool_and(diagnostic) FROM account_api_key)
            AND (SELECT count(*)=1 AND bool_and(balance=0 AND reserved=0) FROM billing_wallet)
            AND NOT EXISTS (SELECT FROM billing_request) AND NOT EXISTS (SELECT FROM billing_wallet_entry)
            AND NOT EXISTS (SELECT FROM account_session) AND NOT EXISTS (SELECT FROM operator_session)
            AND NOT EXISTS (SELECT FROM recharge_order) AND EXISTS (SELECT FROM catalog_model)
        """, "llm_gateway")
        if clean != "t":
            raise AssertionError("A smoke template must have only factory data")
        self.sql("ALTER DATABASE llm_gateway RENAME TO smoke_template")
        self.sql("ALTER DATABASE smoke_template ALLOW_CONNECTIONS false")


@contextmanager
def case_database(case, root, *, disposable=False):
    # Only explicit callers enter this path. Never template fresh installs, WAL/replica
    # fixtures, migration checks or a database requested for physical inspection.
    if os.getenv("SMOKE_PG_TEMPLATE") != "1" or os.getenv("ZOOWAY_TEST_KEEP_PG") == "1":
        with postgres(retain_on_failure=root, disposable=disposable) as database:
            yield database
        return
    cls = type(case)
    pg = cls.__dict__.get("_smoke_template")
    if pg is None:
        pg = PostgresTemplate()
        cls._smoke_template = pg
        cls.addClassCleanup(setattr, cls, "_smoke_template", None)
        cls.addClassCleanup(pg.resources.close)
    pg.root = root
    try:
        if not hasattr(pg, "database"):
            pg.start(disposable)
        pg.sql("CREATE DATABASE llm_gateway TEMPLATE smoke_template")
        yield pg.database
        # All of this case's JVMs must have exited. An active connection fails
        # teardown and preserves the scene, never terminating a consumer for reuse.
        pg.sql("DROP DATABASE llm_gateway")
    except BaseException:
        cls._smoke_template = None
        pg.resources.__exit__(*sys.exc_info())
        raise
