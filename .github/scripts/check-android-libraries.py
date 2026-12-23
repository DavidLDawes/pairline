# SPDX-License-Identifier: MPL-2.0
"""Look up every library in the release APKs in OSV (https://osv.dev).

Run from anywhere: python3 -I .github/scripts/check-android-libraries.py
Fails if one has a known vulnerability that isn't listed in ACCEPTED.
`cargo deny` does the same for the Rust crates.
"""

import json
import pathlib
import re
import subprocess
import sys
import urllib.request

# Vulnerabilities that can't affect Pairline, and why.
ACCEPTED = {
    "GHSA-xxph-c9ww-hj94": "Guava, Java deserialization: Pairline never deserializes Java objects",
}

ANDROID = pathlib.Path(__file__).resolve().parents[2] / "android"
LINE = re.compile(r"--- ([\w.-]+):([\w.-]+)(?::(\S+))?(.*)")


def libraries(flavour):
    """The group:name -> version pairs that Gradle resolves for a release."""
    gradlew = ANDROID / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    command = [str(gradlew), "-q", ":app:dependencies", "--configuration", f"{flavour}ReleaseRuntimeClasspath"]
    tree = subprocess.run(command, cwd=ANDROID, check=True, capture_output=True, text=True).stdout
    if "FAILED" in tree:
        sys.exit("Gradle could not resolve every library")
    found = {}
    for line in tree.splitlines():
        match = LINE.search(line)
        if not match:
            continue
        group, name, version, rest = match.groups()
        # "1.0 -> 1.2", "{strictly 1.2} -> 1.2" or "-> other:name:1.2"
        chosen = re.search(r"-> (\S+)", f"{version or ''} {rest}")
        if chosen:
            *other, version = chosen[1].split(":")
            if len(other) == 2:
                group, name = other
        found[f"{group}:{name}"] = version
    return found


def main():
    found = sorted({pair for flavour in ("play", "foss") for pair in libraries(flavour).items()})
    if len(found) < 50:
        sys.exit(f"only {len(found)} libraries found; did Gradle's output change?")
    queries = [{"package": {"ecosystem": "Maven", "name": name}, "version": version} for name, version in found]
    request = urllib.request.Request(
        "https://api.osv.dev/v1/querybatch",
        json.dumps({"queries": queries}).encode(),
        {"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(request, timeout=60) as response:
        results = json.load(response)["results"]
    if len(results) != len(queries):
        sys.exit("OSV did not answer for every library")
    bad = 0
    for (name, version), result in zip(found, results):
        for vulnerability in result.get("vulns", []):
            reason = ACCEPTED.get(vulnerability["id"])
            bad += reason is None
            print(f"{name}:{version} {vulnerability['id']}: {reason or 'https://osv.dev/' + vulnerability['id']}")
    print(f"{len(found)} libraries checked, {bad} with a vulnerability to look at")
    sys.exit(1 if bad else 0)


main()
