#!/usr/bin/env python3
"""Boundary fitness checks against compiled classes; no application execution."""
import argparse
import re
import subprocess
from pathlib import Path

def dependencies(folder):
    if not any(folder.rglob("*.class")):
        raise SystemExit("Missing compiled classes in "+str(folder))
    proc=subprocess.run(["jdeps","--ignore-missing-deps","-verbose:class","-filter:none",str(folder)],
                        text=True, capture_output=True, check=True, timeout=60)
    pairs=set(re.findall(r"^\s+([\w.$]+)\s+->\s+([\w.$]+)\s+",proc.stdout,re.MULTILINE))
    if not pairs:
        raise SystemExit("No class relationships in "+str(folder))
    return pairs

def inspect(repo):
    app=dependencies(repo/"target/classes")
    frontier=dependencies(repo/"frontier-server/target/classes")
    violations=set()
    edges=set()
    package="dev.onionall.brawler."
    for source,target in app:
        if target.startswith(("org.rocksdb.","crawlercommons.urlfrontier.service.")):
            violations.add((source,target))
        if source.startswith(package+"cli.") and target.startswith(("org.h2.","java.sql.")):
            violations.add((source,target))
        if source.startswith(package) and target.startswith(package):
            a=source[len(package):].split(".")[0]
            b=target[len(package):].split(".")[0]
            if a!=b:
                edges.add((a,b))
    for source,target in frontier:
        if target.startswith((package,"org.h2.")):
            violations.add((source,target))
    print("Distinct class dependency pairs:",len(app),"application,",len(frontier),"frontier")
    print("App directed edges",sorted(edges))
    print("Review mutual package edges",sorted((a,b) for a,b in edges if a<b and (b,a) in edges))
    print("Forbidden storage/ownership edges",len(violations))
    for source,target in sorted(violations):
        print(source,"->",target)
    return int(bool(violations))

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("checkout",type=Path)
    raise SystemExit(inspect(parser.parse_args().checkout.resolve()))
