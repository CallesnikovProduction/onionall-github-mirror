#!/usr/bin/env python3
"""Verify a protected baseline chosen OUTSIDE of either worktree. Never rewrite manifests."""
import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import sys

MANIFEST = "qualification/PROTECTED.sha256"
ROOT = Path(__file__).resolve().parent.parent
EXTERNAL = "qualification/specs.sha256"

def git(*args):
    return subprocess.check_output(["git",*args], cwd=ROOT)

def production(name):
    if name.startswith("frontier-server/src/main/java/") and name.endswith(".java"):
        return "frontier"
    if (name.startswith("src/main/java/") and name.endswith(".java")) or (
            name.startswith("src/main/kotlin/") and name.endswith(".kt")):
        return "application"
    return None

def manifest(raw):
    items = {}
    for line in raw.decode("utf-8").splitlines():
        digest, path = line.split("  ",1)
        if not re.fullmatch("[0-9a-f]{64}", digest) or path in items or ".." in Path(path).parts or path.startswith("/"):
            raise ValueError("Invalid protected manifest")
        items[path]=digest
    return items

def hash_of(file):
    with file.open("rb") as data:
        return hashlib.file_digest(data,"sha256").hexdigest()

def verify(ref, external, owner):
    if not re.fullmatch("[0-9a-f]{40}",ref):
        raise ValueError("Use full baseline commit ID, not a branch")
    git("merge-base","--is-ancestor",ref,"HEAD")
    def original(path):
        return git("show",ref+":"+path)
    seen=[]
    tracked={}
    for entry in git("ls-tree","-r","-z",ref).split(b"\0"):
        if entry:
            attrs,name=entry.decode("utf-8").split("\t",1)
            tracked[name]=attrs.split()[0]
    expected=manifest(original(MANIFEST))
    locked={path for path in tracked if not production(path)}-{MANIFEST}
    if set(expected)!=locked:
        raise SystemExit("Original manifest is incomplete")
    expected[MANIFEST]=hashlib.sha256(original(MANIFEST)).hexdigest()
    for path,digest in expected.items():
        file=ROOT/path
        if (file.is_symlink() or not file.is_file() or not file.resolve().is_relative_to(ROOT)
                or hash_of(file)!=digest or bool(file.stat().st_mode & 0o111)!=(tracked[path]=="100755")):
            seen.append("modified or missing protected file: "+path)
    for command in (["diff","--name-only","-z",ref,"--"],
                    ["diff","--cached","--name-only","-z",ref,"--"],
                    ["ls-files","--others","--exclude-standard","-z"]):
        for entry in git(*command).split(b"\0"):
            if not entry:
                continue
            name=entry.decode("utf-8")
            scope=production(name)
            file=ROOT/name
            if not scope or owner not in {"integration",scope} or file.is_symlink():
                seen.append("out of scope: "+name)
    for name in ("qualification","src/test","frontier-server/src/test","test",".github/workflows"):
        for file in (ROOT/name).rglob("*"):
            path=file.relative_to(ROOT).as_posix()
            if (file.is_file() or file.is_symlink()) and path not in expected:
                if "__pycache__" in file.parts and file.suffix==".pyc" and not file.is_symlink():
                    continue
                seen.append("extra verification input: "+path)
    specs=manifest(original(EXTERNAL))
    if len(specs)!=10 or set(specs)!={p.name for p in external.glob("*.md")}:
        seen.append("wrong external specification set")
    for name,digest in specs.items():
        file=external/name
        if file.is_symlink() or not file.is_file() or hash_of(file)!=digest:
            seen.append("changed or missing specification: "+name)
    if seen:
        for reason in sorted(set(seen)): print(reason,file=sys.stderr)
        return 1
    print("Verified",len(expected)-1,"protected files + trusted manifest and",len(specs),
          "external specs; owner",owner,"baseline",ref)
    return 0

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("baseline")
    parser.add_argument("external",type=Path)
    parser.add_argument("--owner",choices=("none","frontier","application","integration"),default="none")
    args=parser.parse_args()
    raise SystemExit(verify(args.baseline,args.external.resolve(),args.owner))
