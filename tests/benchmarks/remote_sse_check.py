"""Capture the isolated Gateway and Protocol loopback hops during an SSE run."""
import os
import signal
import subprocess
import threading
import time
from contextlib import contextmanager

from benchmarks.sustained_pg_stats import save


@contextmanager
def capture_loopback(case, gateway, protocol, plateau_seconds, jdk=None, procs=None):
    # File descriptors are opened as the ordinary benchmark user. Only the two synthetic HTTP hops
    # in this private namespace are captured. On failure the pcap can be matched to an HTTP request ID.
    directory = case / "wire"
    directory.mkdir(mode=0o700)
    save(directory/"ports.json",dict(gateway=gateway,protocol=protocol))
    pidfile = directory / "tcpdump.pid"
    capture = directory / "both-hops.pcap"
    stopped = threading.Event()

    def sample_lingering_sockets():
        # The first snapshot is after the final scheduled arrival. A 305 s hang remains live
        # for both snapshots. A slow ledger reconciliation can also keep the check open here.
        started = time.monotonic()
        for offset in (5, 30):
            if stopped.wait(max(0, started + plateau_seconds + offset - time.monotonic())):
                return
            match = f"( sport = :{gateway} or dport = :{gateway} or sport = :{protocol} or dport = :{protocol} )"
            with (directory / f"sockets-{offset}s.txt").open("x") as output:
                try:
                    subprocess.run(["ss", "-tinmop", match], stdout=output, stderr=subprocess.STDOUT, timeout=5, check=False)
                except (OSError, subprocess.TimeoutExpired) as error:
                    print(error, file=output)
            if jdk and procs and not stopped.is_set():
                for role in ("gateway", "protocol"):
                    with (directory / f"{role}-threads-{offset}s.txt").open("x") as output:
                        try:
                            subprocess.run([jdk / "bin/jcmd", str(procs[role].pid), "Thread.print", "-l"],
                                           stdout=output, stderr=subprocess.STDOUT, timeout=5, check=False)
                        except (OSError, subprocess.TimeoutExpired) as error:
                            print(error, file=output)

    watcher = threading.Thread(target=sample_lingering_sockets, daemon=True)
    args = ["sudo","-n","sh","-c",'echo "$$" > "$1"; shift; exec tcpdump "$@"',"tcpdump",
            str(pidfile),"-nn","-i","lo","-B","8192","-s","0","-U","-w","-",
            f"tcp and (port {gateway} or port {protocol})"]
    with capture.open("xb") as output, (directory/"tcpdump.log").open("x") as log:
        proc = subprocess.Popen(args,stdout=output,stderr=log)
        try:
            for _ in range(200):
                if proc.poll() is not None:
                    raise RuntimeError((directory/"tcpdump.log").read_text())
                if "listening on lo" in (directory/"tcpdump.log").read_text():
                    break
                time.sleep(.025)
            else:
                raise TimeoutError("tcpdump did not start in the isolated namespace")
            watcher.start()
            yield
        finally:
            stopped.set()
            if watcher.is_alive():
                watcher.join(timeout=6)
            if proc.poll() is None and pidfile.exists():
                pid = int(pidfile.read_text())
                namespace = subprocess.check_output(["sudo","-n","readlink",f"/proc/{pid}/ns/net"],text=True).strip()
                if namespace != os.readlink("/proc/self/ns/net"):
                    raise RuntimeError("Capture process left the isolated network namespace")
                subprocess.run(["sudo","-n","kill",f"-{signal.SIGINT.value}",str(pid)],check=True)
            proc.wait(timeout=15)
