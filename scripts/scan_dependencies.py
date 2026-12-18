"""Check every nested runtime JAR against OSV, using Maven coordinates only."""

import argparse
import hashlib
import json
import re
import sys
import time
from pathlib import Path
from urllib.error import URLError
from urllib.request import Request, urlopen
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]


def coordinates(jar, repo):
    # Resolve the exact bytes packaged by Spring Boot, including transitive dependencies.
    with ZipFile(jar) as package:
        libs = [entry for entry in package.namelist()
                if entry.startswith("BOOT-INF/lib/") and entry.endswith(".jar")]
        if not libs:
            raise ValueError("No packaged libraries found")
        names = {Path(entry).name for entry in libs}
        indexed = {}
        for path in repo.rglob("*.jar"):
            if path.name in names:
                indexed.setdefault(path.name, []).append(path)
        for entry in libs:
            filename = Path(entry).name
            digest = hashlib.sha256(package.read(entry)).digest()
            tools = re.fullmatch(r"spring-boot-jarmode-tools-(.+)\.jar", filename)
            if tools:
                version = tools[1]
                artifact = repo / "org/springframework/boot/spring-boot-loader-tools" / version
                with ZipFile(artifact / f"spring-boot-loader-tools-{version}.jar") as loader:
                    if hashlib.sha256(loader.read("META-INF/jarmode/spring-boot-jarmode-tools.jar")).digest() != digest:
                        raise ValueError("Unrecognized jar mode tools")
                yield "org.springframework.boot:spring-boot-jarmode-tools", version
                continue
            matches = [p.relative_to(repo).parts for p in indexed.get(filename, [])
                       if hashlib.sha256(p.read_bytes()).digest() == digest]
            if len(matches) != 1:
                raise ValueError(f"Could not resolve {filename} unambiguously in the build repository")
            parts = matches[0]
            yield ".".join(parts[:-3]) + ":" + parts[-3], parts[-2]


def check(items):
    payload = {"queries": [{"package": {"ecosystem": "Maven", "name": name}, "version": version}
                           for name, version in items]}
    request = Request("https://api.osv.dev/v1/querybatch", data=json.dumps(payload).encode(),
                      headers={"Content-Type": "application/json"})
    for attempt in range(3):
        try:
            with urlopen(request, timeout=30) as response:
                results = json.load(response)["results"]
            break
        except (URLError, TimeoutError):
            if attempt == 2:
                raise
            time.sleep(2 ** attempt)
    findings = set()
    for (name, version), result in zip(items, results, strict=True):
        if "error" in result or result.get("next_page_token"):
            raise ValueError("Incomplete OSV response")
        for advisory in result.get("vulns", []):
            findings.add((name, version, advisory["id"]))
    for hit in sorted(findings):
        print(*hit)
    print(f"OSV checked {len(items)} libraries, {len(findings)} findings.")
    return bool(findings)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", type=Path, default=Path.home() / ".m2/repository")
    args = parser.parse_args()
    archive, = (ROOT / "target").glob("*.jar")
    sys.exit(int(check(list(coordinates(archive, args.repository)))))
