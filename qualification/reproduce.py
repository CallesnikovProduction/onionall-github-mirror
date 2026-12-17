#!/usr/bin/env python3
"""Run component probes against an already built disposable checkout; never access external services."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
from xml.etree import ElementTree

SOURCE = Path(__file__).resolve().parent
ORIGINAL = "70d63febab5a4cf3a97b0cf47d6bda78171da294"
PIN = "ff1b774bf81343234e6f34878f8b7c9a826371b3e305e96bf0e204895e3562df"

def run(repo, service, repetitions):
    with service.open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != PIN:
            raise SystemExit("Wrong URLFrontier base: expected the pinned 2.4 image artifact")
    actual = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()
    print("HEAD",actual,"original" if actual==ORIGINAL else "different revision",flush=True)
    frontier = repo / "frontier-server/target/classes"
    report = next((repo / "target/surefire-reports").glob("TEST-*.xml"))
    xml = ElementTree.parse(report)
    classpath = xml.find('.//property[@name="surefire.test.class.path"]').get("value")
    native = xml.find('.//property[@name="onionall.content.directory"]').get("value")
    entries = [Path(path).resolve() for path in classpath.split(os.pathsep)]
    if not frontier.is_dir() or (repo / "target/classes") not in entries or not all(p.exists() for p in entries):
        raise SystemExit("Rebuild both modules and run tests in this disposable checkout first.")
    working = Path(tempfile.mkdtemp(prefix="onionall-component-"))
    classes = working / "classes"
    classes.mkdir()
    print("Isolated fixture parent",working,flush=True)
    server_cp = os.pathsep.join(map(str, (classes, frontier, service)))
    local_cp = os.pathsep.join(map(str, (classes,*entries)))
    for release, cp, file in [("11",server_cp,"AdmissionBounds.java"),("25",local_cp,"ArchiveEvidence.java"),
                              ("25",local_cp,"ApplicationBoundaries.java"),("11",server_cp,"ServerFixture.java"),
                              ("25",local_cp,"ClientFixture.java")]:
        subprocess.run(["javac","-proc:none","--release",release,"-cp",cp,"-d",str(classes),str(SOURCE/file)],
                       cwd=working,check=True,timeout=60)
    tasks = [("quota",server_cp,"qualification.AdmissionBounds",[]),
             ("archive",local_cp,"qualification.ArchiveEvidence",[]),
             ("app",local_cp,"qualification.ApplicationBoundaries",[])]
    for n in range(repetitions):
        tasks.append(("delivery-%d"%(n+1),server_cp,"qualification.AdmissionBounds",["delivery"]))
    failed = False
    for label, cp, klass, args in tasks:
        cmd = ["java","--enable-native-access=ALL-UNNAMED","-Djava.io.tmpdir="+str(working),
               "-Donionall.content.directory="+native,"-cp",cp,klass,*args]
        with (working / (label+".log")).open("w") as log:
            result = subprocess.run(cmd, cwd=working, stdout=log, stderr=subprocess.STDOUT, timeout=100)
        print(label,"exit",result.returncode)
        for line in (working / (label+".log")).read_text(errors="replace").splitlines():
            if line.startswith("PASS ") or "AssertionError:" in line:
                print(line)
        failed |= bool(result.returncode)
    exercise_pair(["java","--enable-native-access=ALL-UNNAMED","-Djava.io.tmpdir="+str(working)],
                  server_cp, local_cp, working)
    return int(failed)

def exercise_pair(java, server_cp, local_cp, working):
    import secrets
    from queue import Queue,Empty
    from threading import Thread
    def wait_port(pipe, out, evidence):
        for line in pipe:
            evidence.write(line)
            if line.startswith("FIXTURE_PORT "):
                out.put(int(line.split()[1]))
    # Deliberate process loss ONLY for a fresh fixture subprocess created below.
    # No process-name search, PID-file reads, real user data or system services.
    for phase in ("first","crash-reopen","clean-reopen"):
        credential = secrets.token_hex(24)
        marker = Queue()
        with (working/(phase+".log")).open("w") as log:
            with subprocess.Popen([*java,"-cp",server_cp,"qualification.ServerFixture"],cwd=working,
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                  text=True) as server:
                drain = Thread(target=wait_port,args=(server.stdout,marker,log),daemon=True)
                drain.start()
                try:
                    server.stdin.write(credential+"\n")
                    server.stdin.flush()
                    try:
                        port = marker.get(timeout=20)
                    except Empty:
                        raise RuntimeError("Loopback fixture never became ready: "+phase)
                    result = subprocess.run([*java,"-cp",local_cp,"qualification.ClientFixture",str(port),phase],
                                            cwd=working, text=True, input=credential+"\n"+secrets.token_hex(24)+"\n",
                                            capture_output=True,timeout=45)
                    if result.returncode!=0:
                        raise RuntimeError("Client failed: "+result.stderr.replace(credential,"[suppressed]"))
                    for line in result.stdout.splitlines():
                        if line.startswith("PASS v1 "):
                            print(line,flush=True)
                    if phase=="first":
                        server.kill()
                        if server.wait(timeout=6)>=0:
                            raise RuntimeError("Process loss not established")
                    else:
                        server.stdin.write("finish\n")
                        server.stdin.flush()
                        if server.wait(timeout=20)!=0:
                            raise RuntimeError("Fixture close failure")
                finally:
                    if server.poll() is None:
                        server.kill()
                        server.wait(timeout=6)
                    drain.join(timeout=5)
                    if drain.is_alive():
                        raise RuntimeError("Fixture stream did not terminate")
    print("PASS component: separate JVMs, guarded v1, lost response, committed reservation under process loss and clean reopen")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("checkout",type=Path)
    parser.add_argument("service_jar",type=Path)
    parser.add_argument("--repeats",type=int,choices=range(1,6),default=3)
    options = parser.parse_args()
    raise SystemExit(run(options.checkout.resolve(), options.service_jar.resolve(), options.repeats))
