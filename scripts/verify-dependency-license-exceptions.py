"""Enforce the exact scope of dependency-review-action license exceptions.

The action's purlsMatch ignores versions. Only the reviewed 3.12.0 build
plugin metadata is accepted: its ASF LICENSE is Apache-2.0, while its
META-INF/DEPENDENCIES lists XZ for Java 1.9 as public domain. See:
https://maven.apache.org/plugins/maven-javadoc-plugin/download.cgi
https://tukaani.org/xz/java.html
Maven Central JAR SHA-256:
60b6de6b9fa136a91a92e65a77d7ab0dd76a006792d6c79e77522e39aed2b6cd
Remove or review this exception before accepting another version.
"""

import json
import os
import re
import sys
from urllib.parse import unquote

COORDINATE = "org.apache.maven.plugins:maven-javadoc-plugin"
PACKAGE = "pkg:maven/org.apache.maven.plugins/maven-javadoc-plugin"
VERSION = "3.12.0"
LICENSE = "Apache-2.0 AND BSD-2-Clause AND BSD-3-Clause AND LicenseRef-scancode-public-domain AND MIT"


def verify(changes):
    if not isinstance(changes, list):
        raise ValueError("Dependency review did not return a change list")
    for change in changes:
        if not isinstance(change, dict) or not isinstance(change.get("package_url"), str):
            raise ValueError("Invalid dependency review change")
        purl = change["package_url"]
        package = unquote(re.split(r"[@?#]", purl, maxsplit=1)[0]).lower()
        if package != PACKAGE and change.get("name", "").lower() != COORDINATE:
            continue
        if change.get("change_type") == "removed":
            continue
        if (purl != PACKAGE + "@" + VERSION or change.get("version") != VERSION
                or change.get("manifest") != "pom.xml" or change.get("license") != LICENSE
                or change.get("change_type") != "added"):
            raise ValueError("Unreviewed Maven Javadoc Plugin license exception; review the exact version and metadata")


if __name__ == "__main__":
    try:
        verify(json.loads(os.environ["DEPENDENCY_CHANGES"]))
    except (KeyError, TypeError, ValueError, AttributeError) as error:
        sys.exit(f"License exception scope verification failed: {error}")
    print("Dependency license exception scope verified")
