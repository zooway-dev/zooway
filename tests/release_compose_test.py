"""Check the three shipped deployment models without a daemon, images or a local .env."""
import json
import os
import subprocess
import unittest
from pathlib import Path

DEPLOY = Path(__file__).resolve().parents[1] / "deploy"
EXTERNAL = "standalone/compose.external-pg.yaml"
LOCAL = "standalone/compose.yaml"
CLUSTER = "cluster/compose.yaml"
ROLES = {EXTERNAL: ("app",), LOCAL: ("app",), CLUSTER: ("gateway", "protocol", "control")}
EXTERNAL_JDBC = "jdbc:postgresql://external.invalid:5432/example"


def render(path, **settings):
    # Docker Desktop also needs ProgramFiles and SystemRoot to find the Compose plugin.
    env = {k: os.environ[k] for k in ("PATH", "ProgramFiles", "SystemRoot") if k in os.environ}
    env.update(DOCKER_HOST="unix:///nonexistent-zooway-test/docker.sock",
               CONTROL_ACCOUNTS_DB_PASSWORD="example-db", CONTROL_ACCOUNTS_ADMIN_TOKEN="example-admin",
               CONTROL_ACCOUNTS_SERVICE_TOKEN="example-service", CONTROL_ACCOUNTS_JDBC_URL=EXTERNAL_JDBC,
               CONTROL_ACCOUNTS_DB_USER="external-user")
    env.update(settings)
    model = subprocess.check_output(["docker", "compose", "--env-file", os.devnull, "-f", str(DEPLOY / path),
                                     "config", "--format", "json"], env=env, timeout=20)
    return json.loads(model)["services"]


def image_steps(stage, command):
    # Compose omits the heap file and bind address supplied by the target image.
    dockerfile = (DEPLOY / "standalone/Dockerfile").read_text(encoding="utf-8")
    active = False
    for line in dockerfile.replace("\\\n", " ").splitlines():
        words = line.split()
        if not words:
            continue
        if words[0].upper() == "FROM":
            active = words[-1] == stage
        elif active and words[0].upper() == command:
            yield words[1:]


class ReleaseCompose(unittest.TestCase):
    def test_database_public_port_and_default_heap(self):
        for path, roles in ROLES.items():
            with self.subTest(path=path):
                services = render(path)
                web = "gateway" if path == CLUSTER else "app"
                self.assertEqual([web], [name for name, cfg in services.items() if cfg.get("ports")])
                port, = services[web]["ports"]
                self.assertEqual(("127.0.0.1", "8080", 8088), (port["host_ip"], str(port["published"]), port["target"]))
                db = services["control" if path == CLUSTER else "app"]["environment"]
                if path == EXTERNAL:
                    self.assertNotIn("postgres", services)
                    self.assertEqual(EXTERNAL_JDBC, db["CONTROL_ACCOUNTS_JDBC_URL"])
                    self.assertEqual("external-user", db["CONTROL_ACCOUNTS_DB_USER"])
                else:
                    pg = services["postgres"]["environment"]
                    self.assertEqual(pg["POSTGRES_PASSWORD"], db["CONTROL_ACCOUNTS_DB_PASSWORD"])
                    self.assertEqual(pg["POSTGRES_USER"], db["CONTROL_ACCOUNTS_DB_USER"])
                    jdbc = "jdbc:postgresql://postgres:5432/" + pg["POSTGRES_DB"]
                    self.assertEqual(jdbc, db["CONTROL_ACCOUNTS_JDBC_URL"])
                expected = "1536m" if path == LOCAL else "2560m"
                for role in roles:
                    heap = services[role]["environment"].get("ZOOWAY_DEFAULT_HEAP")
                    if heap:
                        self.assertEqual(expected, heap, role)
                        continue
                    writes = [args for args in image_steps(role, "RUN") if args[-1] == "/opt/zooway/default-heap"]
                    self.assertTrue(writes, role)
                    self.assertEqual(["printf", f"'{expected}\\n'", ">"], writes[-1][:-1], role)

    def test_cluster_routes_and_realtime_callback(self):
        services = render(CLUSTER, ZOOWAY_BIND="0.0.0.0", ZOOWAY_HTTP_PORT="19080",
                          ZOOWAY_JVM_OPTS="-Drole=all", ZOOWAY_PROTOCOL_JVM_OPTS="-Drole=protocol")
        port, = services["gateway"]["ports"]
        self.assertEqual(("0.0.0.0", "19080", 8088), (port["host_ip"], str(port["published"]), port["target"]))
        gateway = services["gateway"]["environment"]
        self.assertEqual("remote", gateway["GATEWAY_CONTROL_MODE"])
        self.assertEqual("remote", gateway["GATEWAY_PROTOCOL_MODE"])
        self.assertEqual("http://control:8081", gateway["GATEWAY_CONTROL_BASE_URL"])
        self.assertEqual("http://protocol:8082", gateway["GATEWAY_PROTOCOL_BASE_URL"])
        self.assertEqual("http://gateway:8080", gateway["GATEWAY_RATE_CALLBACK_URL"])
        self.assertEqual("0.0.0.0", gateway["SERVER_ADDRESS"])
        self.assertEqual("-Drole=protocol", services["protocol"]["environment"]["ZOOWAY_JVM_OPTS"])
        for role in ("gateway", "protocol"):
            self.assertEqual("http://control:8081", services[role]["environment"]["CONTROL_BASE_URL"], role)
        for role in ("protocol", "control"):
            image_env = dict(item.split("=", 1) for args in image_steps(role, "ENV") for item in args if "=" in item)
            self.assertEqual("0.0.0.0", (image_env | services[role]["environment"]).get("SERVER_ADDRESS"), role)

    def test_role_credentials_shared_settings_and_jvm_overrides(self):
        shared = dict(TZ="Asia/Shanghai", CONTROL_BILLING_MODE="usage-only", CONTROL_OBSERVABILITY_MODE="elk",
                      CONTROL_INFERENCE_CAPTURE="raw-frames", CONTROL_TRACE_CAPTURE="none",
                      CONTROL_INFERENCE_KEYWORD_SEARCH="false", ZOOWAY_LOG_REPORT_MODE="pull",
                      ZOOWAY_NODE_SAMPLE_INTERVAL="7s", ZOOWAY_NODE_REPORT_BATCH_SIZE="9",
                      ZOOWAY_DEFAULT_HEAP="1024m", JAVA_TOOL_OPTIONS="-Dexample=true")
        providers = ("DEEPSEEK_API_KEY", "MOONSHOT_API_KEY", "DASHSCOPE_API_KEY", "ARK_API_KEY",
                     "OPENROUTER_API_KEY", "AWS_BEARER_TOKEN_BEDROCK", "AWS_ACCESS_KEY_ID",
                     "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN", "VERTEX_API_KEY", "GOOGLE_APPLICATION_CREDENTIALS")
        inputs = {k: "example-" + k for k in providers}
        inputs.update(ZOOWAY_CREDENTIAL_KEY="example-key", ZOOWAY_JVM_OPTS="-Drole=all",
                      ZOOWAY_GATEWAY_JVM_OPTS="-Drole=gateway", ZOOWAY_CONTROL_JVM_OPTS="-Drole=control")
        for path, roles in ROLES.items():
            services = render(path, **shared, **inputs)
            if "postgres" in services:
                self.assertEqual(shared["TZ"], services["postgres"]["environment"]["TZ"])
            for role in roles:
                with self.subTest(path=path, role=role):
                    env = services[role]["environment"]
                    for key, value in shared.items():
                        self.assertEqual(value, env.get(key), key)
                    opts = inputs.get(f"ZOOWAY_{role.upper()}_JVM_OPTS", inputs["ZOOWAY_JVM_OPTS"])
                    self.assertEqual(opts, env["ZOOWAY_JVM_OPTS"])
                    if path == CLUSTER:
                        self.assertEqual("example-service", env["CONTROL_ACCOUNTS_SERVICE_TOKEN"])
                    control = role in ("app", "control")
                    self.assertEqual("example-admin" if control else None, env.get("CONTROL_ACCOUNTS_ADMIN_TOKEN"))
                    self.assertEqual("example-db" if control else None, env.get("CONTROL_ACCOUNTS_DB_PASSWORD"))
                    self.assertEqual("example-key" if role != "gateway" else None, env.get("ZOOWAY_CREDENTIAL_KEY"))
                    for key in providers:
                        self.assertEqual(inputs[key] if role in ("protocol", "app") else None, env.get(key), key)

    def test_nginx_config_readable_by_non_root_web_user(self):
        copies = [args for args in image_steps("web-base", "COPY") if args[-1] == "/etc/nginx/nginx.conf"]
        self.assertTrue(copies)
        self.assertIn("--chmod=644", copies[-1])
