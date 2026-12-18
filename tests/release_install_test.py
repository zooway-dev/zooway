"""Run the shipped installer offline. Only 'docker compose config' uses the real CLI."""
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
STANDALONE = ROOT / "deploy/standalone"
BASH = shutil.which("bash")


@unittest.skipUnless(os.name == "posix" and BASH, "Use Linux or WSL for the Bash installer")
class Install(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name)
        self.bin = self.home / "bin"
        self.bin.mkdir()
        self.site = self.home / "site folder"
        self.site.mkdir()
        self.file = self.site / ".env"
        self.env = dict(HOME=str(self.home), PATH=os.environ["PATH"], LC_ALL="C",
                        DOCKER_HOST="unix:///nonexistent-zooway-test/docker.sock")
        self.stub("curl", r'''
if [[ $1 == -fsSL ]]; then cp "$SOURCE/deploy/${2#*/deploy/}" "$4"; fi
''')
        self.stub("docker", r'''
case "$*" in
    "compose version --short") echo 5.5.1 ;;
    version*) echo 25.0.0 ;;
    "compose "*" pull")
        if [[ -n ${FAIL_INIT:-} ]]; then exit 84; fi
        if [[ -n ${EXPECT_MKDIR_LOCK:-} ]]; then [[ -d .env.init.lock.d ]] || exit 83; fi
        for key in COMPOSE_ENV_FILES COMPOSE_DISABLE_ENV_FILE COMPOSE_FILE COMPOSE_PROJECT_NAME \
                   CONTROL_ACCOUNTS_DB_PASSWORD CONTROL_ACCOUNTS_ADMIN_TOKEN CONTROL_ACCOUNTS_SERVICE_TOKEN \
                   CONTROL_ACCOUNTS_JDBC_URL CONTROL_ACCOUNTS_DB_USER ZOOWAY_CREDENTIAL_KEY ZOOWAY_PG_DATA; do
            [[ -z ${!key-} ]] || exit 80
        done
        if [[ -n ${FAIL_PULL:-} ]]; then echo 'mock pull denied' >&2; exit 17; fi
        printf '%s\n' "$@" > pull.args ;;
    "compose "*" up -d --wait")
        if [[ -n ${FAIL_UP:-} ]]; then echo 'mock health check failed' >&2; exit 18; fi
        printf '%s\n' "$@" > up.args ;;
    *) exit 81 ;;
esac
''')
        self.stub("chmod", '[[ $1 == -- ]] || exit 82\nexec /bin/chmod "$@"\n')

    def stub(self, name, body):
        script = self.bin / name
        script.write_text("#!/bin/bash\nset -eu\n" + body)
        script.chmod(0o700)

    def install(self, *args, expected=0, **overrides):
        env = dict(self.env, SOURCE=str(ROOT), ZOOWAY_DIR=self.site.name)
        env["PATH"] = str(self.bin) + ":" + env["PATH"]
        env.update(overrides)
        result = subprocess.run([BASH, str(ROOT / "install.sh"), *args], cwd=self.home, env=env,
                                capture_output=True, text=True, timeout=20)
        self.assertEqual(expected, result.returncode, result.stderr)
        return result.stdout + result.stderr

    def config(self, project, override=False):
        flags = ["compose", "--env-file", ".env", "-p", project, "-f", "compose.yaml"]
        if override:
            flags += ["-f", "compose.override.yaml"]
        self.assertEqual(flags + ["pull"], (self.site / "pull.args").read_text().splitlines())
        self.assertEqual(flags + ["up", "-d", "--wait"], (self.site / "up.args").read_text().splitlines())
        data = subprocess.check_output(["docker", *flags, "config", "--format", "json"],
                                       cwd=self.site, env=self.env)
        model = json.loads(data)
        self.assertEqual(project, model["name"])
        if "postgres" in model["services"]:
            self.assertEqual(project + "_pg-data", model["volumes"]["pg-data"]["name"])
        return model["services"]

    def test_modes_ignore_other_compose_projects_and_keep_override(self):
        (self.home / "other.env").write_text("CONTROL_ACCOUNTS_DB_PASSWORD=unrelated\n")
        for mode, project, role in (("--standalone", "zooway-studio", "app"), ("--cluster", "zooway-cluster", "control")):
            self.site = self.home / project
            self.site.mkdir()
            (self.site / ".env").write_text("CONTROL_ACCOUNTS_ADMIN_TOKEN = unused\n"
                                            "CONTROL_ACCOUNTS_ADMIN_TOKEN: 'active'\nZOOWAY_IMAGE_TAG=v0.0.1\n")
            (self.site / "compose.override.yaml").write_text(f"services:\n  {role}:\n    environment:\n      EXTRA: here\n")
            output = self.install(mode, COMPOSE_PROJECT_NAME="other", COMPOSE_FILE="missing",
                                  COMPOSE_ENV_FILES=str(self.home / "other.env"), COMPOSE_DISABLE_ENV_FILE="1",
                                  CONTROL_ACCOUNTS_DB_PASSWORD="sample", ZOOWAY_CREDENTIAL_KEY="placeholder",
                                  CONTROL_ACCOUNTS_SERVICE_TOKEN="service", CONTROL_ACCOUNTS_ADMIN_TOKEN="active")
            self.assertIn(f"exec -T {role} printenv CONTROL_ACCOUNTS_ADMIN_TOKEN", output)
            self.assertNotIn("grep -F", output)
            services = self.config(project, override=True)
            env = services[role]["environment"]
            self.assertEqual("active", env["CONTROL_ACCOUNTS_ADMIN_TOKEN"])
            self.assertEqual("here", env["EXTRA"])
            self.assertEqual("sample", services["postgres"]["environment"]["POSTGRES_PASSWORD"])
            pg_mount = next(v for v in services["postgres"]["volumes"] if v["target"] == "/var/lib/postgresql/data")
            self.assertEqual("pg-data", pg_mount["source"])
            for name, service in services.items():
                if name == "postgres":
                    continue
                self.assertTrue(service["image"].endswith(":v0.0.1"))
                if name == "gateway":
                    self.assertNotIn("ZOOWAY_CREDENTIAL_KEY", service["environment"])
                else:
                    self.assertEqual("placeholder", service["environment"]["ZOOWAY_CREDENTIAL_KEY"])
                if mode == "--cluster":
                    self.assertEqual("service", service["environment"]["CONTROL_ACCOUNTS_SERVICE_TOKEN"])

    def test_external_literals_reinstall_and_no_secret_output(self):
        value = "a'b$c\"d\\e\\"
        args = ("--external-pg", "--db-host", "example.invalid", "--db-name", "中文 db/#", "--db-password", value)
        self.assertNotIn(value, self.install(*args))
        before = self.file.read_bytes()
        self.install(*args)
        self.assertEqual(before, self.file.read_bytes())
        env = self.config("zooway-external-pg")["app"]["environment"]
        # 'config' escapes dollars for re-parsing. Check the interpolation input byte for byte too.
        self.assertEqual(value.replace("$", "$$"), env["CONTROL_ACCOUNTS_DB_PASSWORD"])
        inputs = subprocess.check_output(["docker", "compose", "--env-file", ".env", "-f", "compose.yaml",
                                          "config", "--environment"], cwd=self.site, env=self.env)
        self.assertIn(b"CONTROL_ACCOUNTS_DB_PASSWORD=" + value.encode(), inputs.splitlines())
        self.assertTrue(env["CONTROL_ACCOUNTS_JDBC_URL"].endswith("/%E4%B8%AD%E6%96%87%20db%2F%23"))
        for url in ("jdbc:postgresql://db/example?password=hidden-example", "invalid-hidden-example"):
            extra = ("--db-host", "other") if url.startswith("jdbc:") else ()
            output = self.install("--external-pg", *extra, CONTROL_ACCOUNTS_JDBC_URL=url, expected=1)
            self.assertNotIn("hidden-example", output)
        self.assertEqual(before, self.file.read_bytes())

    def test_dotenv_last_assignment_comments_and_escaped_quotes(self):
        original = ("NOTE='first\nCONTROL_ACCOUNTS_SERVICE_TOKEN=inside\nlast'\n"
                    "CONTROL_ACCOUNTS_DB_PASSWORD = first\nCONTROL_ACCOUNTS_DB_PASSWORD: 'Let\\'s go' # note\n"
                    "CONTROL_ACCOUNTS_ADMIN_TOKEN= # literal\nZOOWAY_CREDENTIAL_KEY=sample#value\n")
        self.file.write_text(original)
        self.install(CONTROL_ACCOUNTS_DB_PASSWORD="Let's go", CONTROL_ACCOUNTS_ADMIN_TOKEN="# literal",
                     ZOOWAY_CREDENTIAL_KEY="sample#value")
        self.assertTrue(self.file.read_text().startswith(original))
        self.assertIn("\nCONTROL_ACCOUNTS_SERVICE_TOKEN=", self.file.read_text()[len(original):])
        env = self.config("zooway-studio")["app"]["environment"]
        self.assertEqual("Let's go", env["CONTROL_ACCOUNTS_DB_PASSWORD"])
        self.assertEqual("# literal", env["CONTROL_ACCOUNTS_ADMIN_TOKEN"])
        self.assertEqual("sample#value", env["ZOOWAY_CREDENTIAL_KEY"])

    def test_conflicts_and_interpolation_fail_before_write(self):
        for value in ("'old'", '"${OTHER}"', "$OTHER", "'unterminated"):
            line = f"ZOOWAY_CREDENTIAL_KEY: {value}\n"
            self.file.write_text(line)
            self.install(expected=1, ZOOWAY_CREDENTIAL_KEY="new")
            self.assertEqual(line, self.file.read_text())
            self.assertFalse((self.site / "compose.yaml").exists())

    def test_bsd_tools_directory_lock_and_standalone_helper(self):
        # Exercise the no-flock path and reject GNU stat flags, even on Linux CI.
        for tool in ("dirname", "bash", "cat", "cp", "mkdir", "mktemp", "mv", "od", "rm", "rmdir", "tr"):
            (self.bin / tool).symlink_to(shutil.which(tool))
        self.stub("stat", '[[ $1 == -f && $2 == %Lp ]] || exit 1\nexec /usr/bin/stat -c %a -- "$4"\n')
        self.stub("sleep", "exit 0\n")
        self.env["PATH"] = str(self.bin)
        self.install(EXPECT_MKDIR_LOCK="1")
        lock = self.site / ".env.init.lock.d"
        self.assertFalse(lock.exists())
        lock.mkdir()
        self.file.unlink()
        result = subprocess.run([BASH, "init-env.sh"], cwd=self.site, env=self.env, capture_output=True, timeout=10)
        self.assertNotEqual(0, result.returncode)
        self.assertIn(b"Timed out waiting", result.stderr)
        self.assertTrue(lock.is_dir())
        self.assertFalse(self.file.exists())
        lock.rmdir()
        subprocess.run([BASH, "init-env.sh"], cwd=self.site, env=self.env, capture_output=True, check=True)
        self.assertEqual(4, len(self.file.read_text().splitlines()))
        self.assertFalse(lock.exists())

    def test_symlinks_and_persisted_volume_conflicts(self):
        other = self.home / "elsewhere"
        other.write_text("untouched")
        self.file.symlink_to(other)
        self.assertIn("non-regular", self.install(expected=1))
        self.assertEqual("untouched", other.read_text())
        self.file.unlink()
        hint = f"PostgreSQL Data  : {self.home / 'db folder'} "
        self.assertIn(hint, self.install(ZOOWAY_PG_DATA="./db folder"))
        before = self.file.read_bytes()
        self.assertIn(hint, self.install())
        self.assertEqual(before, self.file.read_bytes())
        self.assertIn("conflicts", self.install(ZOOWAY_PG_DATA="./other", expected=1))
        self.assertEqual(before, self.file.read_bytes())
        self.assertFalse((self.home / "other").exists())

    def test_docker_errors_and_file_permissions(self):
        result = self.install(FAIL_PULL="1", expected=17)
        self.assertIn("mock pull denied", result)
        self.assertEqual(0o600, self.file.stat().st_mode & 0o777)
        self.assertFalse(list(self.site.glob(".permcheck.*")))
        self.assertFalse((self.site / "up.args").exists())
        self.assertIn("mock health check failed", self.install(FAIL_UP="1", expected=18))

    def test_failed_secret_generation_stops_before_pull(self):
        self.stub("od", "exit 19\n")
        self.install(FAIL_INIT="1", expected=19)
        self.assertFalse(self.file.exists())
        self.assertFalse(list(self.site.glob(".env.init.????????")))

    def test_collector_can_override_logstash(self):
        env = dict(self.env, COLLECTOR_PULL_DIR=str(self.home), COLLECTOR_ELASTICSEARCH_URL="http://es.invalid",
                   COLLECTOR_LOGSTASH_HOST="logs.invalid:5045")
        data = subprocess.check_output(["docker", "compose", "--env-file", "/dev/null", "-f", "compose.yaml",
                                        "config", "--format", "json"], cwd=ROOT / "deploy/collector", env=env)
        filebeat = json.loads(data)["services"]["filebeat"]["environment"]
        self.assertEqual("logs.invalid:5045", filebeat["COLLECTOR_LOGSTASH_HOST"])

    def test_entrypoints_yield_to_class_list_flags(self):
        for name in ("start.sh", "start-service.sh"):
            script = (STANDALONE / name).read_text()
            # Evaluate only the argument builder. No JVM or nginx process is started.
            builder = script[script.index("split_jvm_opts()"):script.index('java "${jvm_args[@]}"')].removesuffix("exec ")
            builder = builder.replace("[[ -f /opt/zooway/app.aot ]]", "true")
            command = [BASH, "-euc", builder + 'printf "%s\\n" "${jvm_args[@]}"']
            self.assertIn(b"-XX:AOTMode=auto", subprocess.check_output(command, env=self.env))
            for source, flag in (("JAVA_TOOL_OPTIONS", "DumpLoadedClassList"), ("ZOOWAY_JVM_OPTS", "SharedClassListFile")):
                env = dict(self.env, ZOOWAY_DEFAULT_HEAP="888m")
                env[source] = f'-XX:{flag}="/tmp/path with spaces"'
                args = subprocess.check_output(command, env=env)
                self.assertNotIn(b"AOTCache", args)
                self.assertNotIn(b"AOTMode", args)
                self.assertIn(b"-Xmx888m", args)
