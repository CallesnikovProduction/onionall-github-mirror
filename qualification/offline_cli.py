#!/usr/bin/env python3
"""Black-box local CLI discovery, reporting and publication tests. Never request a crawl."""
import argparse
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import unittest

# Parser-only test usage: same approved identity label as the packaged CLI's
# offline discovery fixtures. No transport invocation; local contact trap below.
ORIGIN = "http://juhanurmihxlp77nkq76byazcldy2hlmovfu2epvl5ankdibsot4csyd.onion"
SECRET = "no-personal-data-synthetic-token"

class LocalInspection(unittest.TestCase):
    def setUp(self):
        local = tempfile.TemporaryDirectory(prefix="offline-e2e-")
        self.addCleanup(local.cleanup)
        self.here = Path(local.name)
        self.source = self.here/"evidence.html"
        self.report = self.here/"links.jsonl"
        self.trap = socket.socket()
        self.addCleanup(self.trap.close)
        self.trap.bind(("127.0.0.1",0))
        self.trap.listen(5)
        self.trap.setblocking(False)

    def invoke(self, ok=True):
        original = self.source.read_bytes()
        result = subprocess.run([app, "discover", str(self.source), "--base-url", ORIGIN+"/dir/f",
                                 "--socks-port", str(self.trap.getsockname()[1]),
                                 "--json", "--export", str(self.report)],
                                cwd=self.here, timeout=18, capture_output=True, text=True,
                                env=dict(os.environ, HOME=str(self.here), NO_COLOR="1"))
        self.assertEqual(result.returncode==0,ok, (result.stderr+result.stdout)[:100])
        self.assertEqual(self.source.read_bytes(), original)
        self.assertNotIn(SECRET, result.stderr+result.stdout)
        self.assertNotIn("\x1b",result.stdout+result.stderr)
        with self.assertRaises(BlockingIOError):
            peer,_=self.trap.accept()
            peer.close()
        if ok:
            self.assertTrue(self.report.is_file())
            self.assertNotIn(SECRET, self.report.read_text(encoding="utf-8"))
            report = json.loads(result.stdout)
            self.assertEqual((report["network_requests"],report["admitted"]), (0,0))
            self.assertTrue(all(not x["admitted"] for x in report["links"]))
            entries=[json.loads(line) for line in self.report.read_text(encoding="utf-8").splitlines()]
            self.assertEqual(report["links"],entries)
            return report
        return result.stderr+result.stdout

    def test_offline_identity(self):
        rows=["?q=1&amp;r=2","?q=1&amp;r=2#same","?r=2&amp;q=1","/Case","/case",
              "https://"+SECRET+"@example.invalid/"]
        self.source.write_text('<base href="https://fixture.invalid/">'+''.join(
            '<a href="'+href+'">local</a>' for href in rows),encoding="utf-8")
        result=self.invoke()
        self.assertEqual((result["processed"],result["unique"],result["duplicates"],result["rejected"]),
                         (6,4,1,1))
        self.assertEqual([x["normalized_target"] for x in result["links"][:5]],
                         [ORIGIN+suffix for suffix in ("/dir/f?q=1&r=2","/dir/f?q=1&r=2",
                                                      "/dir/f?r=2&q=1","/Case","/case")])
        self.assertIsNone(result["links"][5]["normalized_target"])
        saved=self.report.read_bytes()
        self.invoke(ok=False)
        self.assertEqual(self.report.read_bytes(),saved)

    def test_reference_cap(self):
        self.source.write_text('<a href="/a">A</a>'*1001,encoding="utf-8")
        result=self.invoke()
        self.assertTrue(result["truncated"])
        self.assertEqual((result["processed"],result["links_found"],len(result["links"])),(1000,1001,1000))
        self.assertEqual((result["unique"],result["duplicates"]), (1,999))

    def test_input_cap_before_export(self):
        self.source.write_bytes(b" "*(4*1024*1024+1))
        self.assertRegex(self.invoke(ok=False),r"4 MiB|size limit|too large")
        self.assertFalse(self.report.exists())

if __name__=="__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("checkout",type=Path)
    app = (parser.parse_args().checkout/"target/onionall/bin/onionall").resolve(strict=True)
    unittest.main(argv=["offline_cli"],verbosity=2)
