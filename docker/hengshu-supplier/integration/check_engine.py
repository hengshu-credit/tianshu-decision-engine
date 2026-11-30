"""Run the project's actual Java HTTP and QL runtime against a running supplier fixture."""

import argparse
import os
from pathlib import Path
import subprocess
import tempfile
from xml.etree import ElementTree


def check(member, bindings, url, repo):
    report = repo / "rule-engine-server/target/surefire-reports/TEST-com.hengshucredit.rule.server.service.ExternalApiInvokeServiceTest.xml"
    props = ElementTree.parse(report).findall(".//property")
    cp = next(p.attrib["value"] for p in props if p.attrib["name"] == "java.class.path")
    source = Path(__file__).with_name("EngineProbe.java").resolve()
    with tempfile.TemporaryDirectory() as output:
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", cp, "-d", output, str(source)], check=True)
        run = subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", output + os.pathsep + cp,
                              "com.hengshucredit.rule.server.service.EngineProbe",
                              str(member), str(bindings), url], capture_output=True)
        for line in (run.stdout + run.stderr).decode("utf8", "replace").splitlines():
            if line.startswith(("PASS ", "Exception in thread", "Caused by:", "\tat com.hengshucredit.rule.server.service.EngineProbe.")):
                print(line)
        if run.returncode:
            raise SystemExit(run.returncode)


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("member", type=Path)
    p.add_argument("bindings", type=Path)
    p.add_argument("url")
    p.add_argument("--repo", type=Path, default=Path.cwd())
    a = p.parse_args()
    check(a.member, a.bindings, a.url, a.repo)
