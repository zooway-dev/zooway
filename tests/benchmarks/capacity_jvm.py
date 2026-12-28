"""JDK 21 fixture setup and archive-verified JDK 25 application processes."""
import hashlib
import json
import os
import shutil
import subprocess
import time
import urllib.error
import urllib.request
from contextlib import contextmanager
from pathlib import Path
from zipfile import ZipFile

from accounts_smoke import wait_for_model_key
from benchmarks.sustained_pg_stats import save
from billing_latency_smoke import MODEL, configure
from chat_chain_smoke import HOST, service
from control_modes_smoke import unused_port


def application_jar(root, role):
    jars = [p for p in (root / role / "target").glob(role + "-*.jar")
            if not p.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar", "-runtime.jar"))]
    if len(jars) != 1:
        raise ValueError(f"Expected one executable {role} JAR under {root}, found {len(jars)}")
    return jars[0]


def digest(path):
    checksum = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024*1024), b""):
            checksum.update(block)
    return checksum.hexdigest()


@contextmanager
def launch_in(base, group):
    pid = str(os.getpid())
    (group / "cgroup.procs").write_text(pid)
    try:
        yield
    finally:
        (base / "driver/cgroup.procs").write_text(pid)


def wait_ready(port, proc, log):
    path = f"http://{HOST}:{port}/readyz"
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline and proc.poll() is None:
        try:
            with urllib.request.urlopen(path, timeout=.5) as resp:
                if resp.status == 200 and resp.geturl() == path and json.load(resp) == {"status": "ready", "missing": []}:
                    return time.time()
        except (OSError, urllib.error.URLError):
            pass
        time.sleep(.08)
    raise RuntimeError(f"Failed readiness. {log.read_text(errors='replace')[-2400:]}")


def configure_db(case, config, admin, mock, *, comparison=False):
    setup = case / "setup"
    setup.mkdir()
    fixed = dict(config, JAVA_TOOL_OPTIONS="-Xms128m -Xmx1024m -XX:ActiveProcessorCount=2",
                 GATEWAY_CONTROL_EMBEDDED_PORT=str(unused_port()), ZOOWAY_LOG_DIR=str(setup/"logs"))
    # A scaling Pod sees an existing, published channel. Let a different JVM obtain
    # the real Protocol validation before timing. No model request warms the measured JVM.
    if comparison:
        # The new endpoint needs Protocol approval, then a second directory refresh.
        # Only the disposable setup JVM polls faster. Measured processes retain their defaults.
        fixed.update(CONTROL_CATALOG_REFRESH_INTERVAL="150ms", GATEWAY_ACCOUNTS_REFRESH_INTERVAL="150ms")
    with service("gateway", fixed, setup, real_catalog=True) as port:
        if comparison:
            from benchmarks import capacity_conversation
            team, key = capacity_conversation.configure(port, mock, admin)
            wait_for_model_key(port, key, [capacity_conversation.MODEL])
            return team, key
        team, key = configure(port, mock, admin)
        wait_for_model_key(port, key, [MODEL])
        return team, key


@contextmanager
def node(case, role, cache, training, config, base, group, args):
    folder = case / role
    folder.mkdir()
    jar = args.work/"extracted"/role/(role+"-bench.jar")
    gc = folder/"gc.log"
    aot = folder/"aot.log"
    flags = ["-Xms128m", "-Xmx1024m", "-Xss512k", "-XX:MaxDirectMemorySize=384m",
             "-XX:ActiveProcessorCount=2", "-XX:NativeMemoryTracking=summary", "-XX:+UseG1GC",
             "-XX:+UseCompactObjectHeaders", f"-Xlog:gc*,safepoint=info:file={gc}:timemillis,uptime,level,tags:filecount=0"]
    if training:
        if cache.exists():
            raise FileExistsError(cache)
        flags += [f"-XX:AOTCacheOutput={cache}", "-Xlog:aot=info,aot+training=debug"]
    else:
        assert cache.is_file(), cache
        flags += [f"-XX:AOTCache={cache}", "-XX:AOTMode=on", f"-Xlog:aot=info:file={aot}:uptime,level,tags:filecount=0"]
    env = {k:os.environ[k] for k in ("PATH","LANG","TMPDIR") if k in os.environ}
    env.update(JAVA_HOME=str(args.jdk25), SERVER_ADDRESS=HOST)
    env.update(config)
    env.setdefault("SERVER_PORT", str(unused_port()))
    port = int(env["SERVER_PORT"])
    cmd = [str(args.jdk25/"bin/java"), *flags, "-jar", str(jar)]
    save(folder/"command.json", cmd)
    with (folder/"service.log").open("wb") as log, launch_in(base,group):
        proc = subprocess.Popen(cmd, cwd=folder, env=env, stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT)
    try:
        wait_ready(port, proc, folder/"service.log")
        if not training:
            assert "Opened AOT cache "+str(cache) in aot.read_text(), aot
        yield port, proc
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(240)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
                raise


def extract(args, roles):
    # Keep the same application JAR in both transports. Only this benchmark launcher's
    # class path includes the optional io_uring classes and matching Linux native library.
    artifacts = {}
    for role in roles:
        dest = args.work / "extracted" / role
        executable = dest / (role + "-bench.jar")
        jar = application_jar(args.artifacts, role)
        libs = []
        if args.uring_libs and role != "control":
            libs = sorted(args.uring_libs.glob("netty-transport-*-io_uring-*.jar"))
            if len(libs) != 2:
                raise ValueError("Expected Netty's io_uring classes and the matching native JAR")
        artifacts[role] = digest(jar)
        inputs = {"application": artifacts[role], "nativeJars": {lib.name: digest(lib) for lib in libs}}
        stamp = dest / "training-inputs.json"
        if dest.exists():
            if (stamp.is_file() and json.loads(stamp.read_text()) == inputs and executable.is_file()
                    and (dest / "application.jar").is_file()):
                continue
            raise ValueError(f"{dest} contains different or incomplete training inputs. Supply a fresh --work directory")
        subprocess.run([args.jdk25 / "bin/java", "-Djarmode=tools", "-jar", jar, "extract",
                        "--destination", dest], check=True)
        application = (dest / jar.name).rename(dest / "application.jar")
        with ZipFile(application) as archive:
            lines = archive.read("META-INF/MANIFEST.MF").decode().splitlines()
        main_class = next(line for line in lines if line.startswith("Main-Class: "))
        # Leyden follows relative manifest entries. An absolute file: URL loads at
        # runtime but gets reported as "Unsupported location" when the cache is written.
        for lib in libs:
            shutil.copy2(lib, dest / "lib" / lib.name)
        classpath = "Class-Path: application.jar" + "".join(" lib/" + path.name for path in libs)
        # JAR manifest continuation lines may hold at most 72 bytes.
        folded = "\r\n ".join(classpath[i:i+65] for i in range(0, len(classpath), 65))
        manifest = f"Manifest-Version: 1.0\r\n{main_class}\r\n{folded}\r\n\r\n"
        with ZipFile(executable, "x") as launcher:
            launcher.writestr("META-INF/MANIFEST.MF", manifest)
        save(stamp, inputs)
    return artifacts


def transport(pid):
    names = set()
    for thread in Path(f"/proc/{pid}/task").iterdir():
        try:
            names.add((thread / "comm").read_text().strip())
        except FileNotFoundError:
            continue
    # Linux comm truncates long thread names. fdinfo confirms which kernel facility is open.
    fds = []
    for fd in Path(f"/proc/{pid}/fd").iterdir():
        try:
            fds.append(os.readlink(fd))
        except FileNotFoundError:
            pass
    return {"ioUringFds": fds.count("anon_inode:[io_uring]"),
            "nettyThreads": sorted(name for name in names if name.startswith("reactor-http"))}


def archived_transport(jdk, cache, launcher, uring):
    package, prefix = ("uring", "IoUring") if uring else ("epoll", "Epoll")
    expected = {f"io.netty.channel.{package}.{prefix}{kind}" for kind in ("SocketChannel", "IoHandler")}
    cmd = [jdk / "bin/java", "-Xmx1024m", "-XX:ActiveProcessorCount=2", "-XX:+UseG1GC",
           "-XX:+UseCompactObjectHeaders", "-XX:AOTMode=on", f"-XX:AOTCache={cache}",
           "-XX:+PrintSharedArchiveAndExit", "-jar", launcher]
    archived = set()
    # The diagnostic also dumps the symbol table. Retain only actual application class entries.
    with subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as process:
        for line in process.stdout:
            if b"io.netty.channel." in line and line.rstrip().endswith(b" app_loader"):
                name = line.split()[-2].decode()
                if name in expected:
                    archived.add(name)
    if process.returncode or archived != expected:
        raise RuntimeError(f"{cache}: expected archived transport classes {expected}, found {archived}")
    return {"sha256": digest(cache), "classes": sorted(archived)}
