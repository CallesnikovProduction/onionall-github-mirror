#!/usr/bin/env python3
"""Small diagnostic mutation audit, never edits the working tree or class output.
The target is status assessment, not package-wide mutation coverage. Unsupported
source revisions are reported as such, not silently counted as killed mutants.
"""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
from xml.etree import ElementTree

MUTANTS=[
    ("omit_held"," + counts.held()","","outstanding work not identified"),
    ("omit_wait"," + counts.scheduledWait()","","outstanding work not identified"),
    ("false_success","State.UNKNOWN, Completion.UNKNOWN, \"TERMINAL_PROVENANCE_UNKNOWN\"",
                     "State.COMPLETE, Completion.COMPLETE, \"TERMINAL_PROVENANCE_UNKNOWN\"",
                     "scheduler-only evidence became success"),
    ("absent_is_complete","State.UNKNOWN, Completion.UNKNOWN, \"AUTHORITATIVE_READBACK_UNAVAILABLE\"",
                     "State.COMPLETE, Completion.COMPLETE, \"AUTHORITATIVE_READBACK_UNAVAILABLE\"",
                     "missing evidence became a fact"),
]

def exercise(cwd,name,body,classpath,native):
    test = Path(__file__).resolve().parent/"ApplicationBoundaries.java"
    folder=cwd/name
    folder.mkdir()
    source=folder/"JobStatus.java"
    source.write_text(body,encoding="utf-8")
    subprocess.run(["javac","-proc:none","--release","25","-d",str(folder),"-cp",classpath,str(source),str(test)],
                   cwd=folder,check=True,timeout=45)
    return subprocess.run(["java","--enable-native-access=ALL-UNNAMED","-Djava.io.tmpdir="+str(folder),
                           "-Donionall.content.directory="+native,"-cp",str(folder)+os.pathsep+classpath,
                           "qualification.ApplicationBoundaries"],cwd=folder,capture_output=True,text=True,timeout=60)

def run(repo):
    report = next((repo/"target/surefire-reports").glob("TEST-*.xml"))
    props = {x.get("name"):x.get("value") for x in ElementTree.parse(report).findall(".//property")}
    classpath=props["surefire.test.class.path"]
    native=props["onionall.content.directory"]
    if repo/"target/classes" not in {Path(i).resolve() for i in classpath.split(os.pathsep)}:
        raise SystemExit("Stale Surefire data")
    source=repo/"src/main/java/dev/onionall/brawler/admission/JobStatus.java"
    original=source.read_text(encoding="utf-8")
    rejected=0
    with tempfile.TemporaryDirectory(prefix="status-mutants-") as tmp:
        cwd=Path(tmp)
        baseline=exercise(cwd,"control",original,classpath,native)
        if baseline.returncode!=0:
            raise SystemExit("Unmodified control failed; no mutation score")
        print("CONTROL passed")
        for name,old,new,assertion in MUTANTS:
            if original.count(old)!=1:
                print(name,"UNSUPPORTED revision")
                continue
            result=exercise(cwd,name,original.replace(old,new),classpath,native)
            if result.returncode==0:
                print(name,"SURVIVED")
            elif "java.lang.AssertionError: "+assertion in result.stderr:
                print(name,"KILLED:",assertion)
                rejected+=1
            else:
                print(name,"INCONCLUSIVE: unrelated failure")
    print(rejected,"detected in",len(MUTANTS),"selected status mutants; not project coverage")
    return int(rejected!=len(MUTANTS))

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("checkout",type=Path)
    raise SystemExit(run(parser.parse_args().checkout.resolve()))
