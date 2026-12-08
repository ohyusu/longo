#!/usr/bin/env python3
"""Run managed checkout and delivery qualification against one frozen worker build on Linux."""

import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import uuid
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
HOST = ROOT / "product/longo-product-host"
SUITES = ("ProductManagedDeliveryCombinedTest", "WorkspaceResourceReadyModeTest")
PACKAGE = "io.github.ohyusu.longo.producthost.session"


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def require_passed(report):
    suite = ET.parse(report).getroot()
    cases = suite.findall("testcase")
    if not cases or len(cases) != int(suite.attrib["tests"]):
        raise ValueError(f"Missing test cases in {report}")
    for status in ("skipped", "failures", "errors"):
        if int(suite.attrib[status]) != 0:
            raise ValueError(f"{status} in {report}")
    if any(case.find(tag) is not None for case in cases for tag in ("skipped", "failure", "error")):
        raise ValueError(f"Unsuccessful test case in {report}")
    print(f"{report.name}: {len(cases)} passed", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--worker-jdk", type=Path, required=True, help="JDK 17 for the Git worker")
    parser.add_argument("--maven-repo", type=Path, required=True, help="Maven repository containing the paired upstream")
    parser.add_argument("--output", type=Path, required=True, help="new directory for frozen JARs and reports")
    args = parser.parse_args()
    jdk = args.worker_jdk.resolve(strict=True)
    repository = args.maven_repo.resolve(strict=True)
    output = args.output.resolve()
    output.mkdir(mode=0o700)
    archives = output / "runtime"
    archives.mkdir(mode=0o700)
    maven = [str(ROOT / "mvnw"), "-B", "-ntp", f"-Dmaven.repo.local={repository}",
             "-Pmanaged-product", "-pl", ":longo-product-host"]
    subprocess.run([*maven, "-am", "-DskipTests", "install"], cwd=ROOT, check=True)
    resolved = output / "resolved-classpath"
    subprocess.run([*maven, "org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath",
                    "-DincludeScope=runtime", f"-Dmdep.outputFile={resolved}"], cwd=ROOT, check=True)
    version = ET.parse(ROOT / "pom.xml").getroot().findtext("{*}version")
    host = HOST / "target" / f"longo-product-host-{version}.jar"
    jars = []
    for index, jar in enumerate([host, *map(Path, resolved.read_text().strip().split(os.pathsep))]):
        if not jar.is_absolute() or not jar.is_file() or jar.suffix != ".jar":
            raise ValueError(f"Expected an absolute runtime JAR: {jar}")
        frozen = archives / f"{index:03d}-{jar.name}"
        shutil.copyfile(jar, frozen)
        jars.append(frozen)
    classpath = os.pathsep.join(map(str, jars))
    files = [*jars, *(jdk / name for name in ("release", "bin/java", "lib/modules"))]
    hashes = {path: sha256(path) for path in files}
    (output / "SHA256SUMS").write_text("".join(f"{digest}  {path}\n" for path, digest in hashes.items()))
    (HOST / "target/test-user-home").mkdir(mode=0o700, exist_ok=True)
    for mask in ("0022", "0077"):
        run = output / mask
        run.mkdir(mode=0o700)
        fixtures = run / "fixtures"
        fixtures.mkdir(mode=0o700)
        # A unique suffix prevents an older (possibly skipped) suite from being accepted.
        suffix = f"checkout-{mask}-{uuid.uuid4().hex}"
        try:
            result = subprocess.run([*maven, "-o", "surefire:test", f"-Dtest={','.join(SUITES)}",
                                     f"-Dcfa.worker.jdk={jdk}", f"-Dcfa.worker.classpath={classpath}",
                                     f"-Dsurefire.reportNameSuffix={suffix}", f"-DargLine=-Djava.io.tmpdir={fixtures}"],
                                    cwd=ROOT, umask=int(mask, 8))
            for name in SUITES:
                report = HOST / "target/surefire-reports" / f"TEST-{PACKAGE}.{name}-{suffix}.xml"
                if report.exists():
                    shutil.copyfile(report, run / f"TEST-{name}.xml")
            result.check_returncode()
            for name in SUITES:
                require_passed(run / f"TEST-{name}.xml")
        finally:
            for path, expected in hashes.items():
                if sha256(path) != expected:
                    raise ValueError(f"Frozen worker artifact changed under umask {mask}: {path}")


if __name__ == "__main__":
    main()
