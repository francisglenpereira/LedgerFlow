"""Fails if any resolved Java runtime dependency has a known advisory in OSV (https://osv.dev).

Usage:
  cd backend && ./mvnw -B -q dependency:list -DincludeScope=runtime -DoutputFile=target/dependencies.txt
  python scripts/osv_check.py backend/target/dependencies.txt
Only public package names and versions are sent.
ACCEPTED lists reviewed advisories that cannot be patched on this Spring line; remove entries after upgrading.
"""
import json
import re
import sys
import urllib.request

_NO_FIX = "no Spring 6.2 release on Maven Central fixes it; "
ACCEPTED = {
    "GHSA-j9f9-w8pj-32f8": _NO_FIX + "needs Server-Sent Events with view fragments, which are not used",
    "GHSA-pc63-qcmh-9cmg": _NO_FIX + "needs XsltView, which is not used (JSON API and static files only)",
    "GHSA-549f-4rpc-3rw9": _NO_FIX + "needs server-side rendering of binding errors, which is not used",
}
COORDINATE = re.compile(r"^\s*([\w.\-]+):([\w.\-]+):jar(?::[\w.\-]+)?:([\w.\-]+):(?:compile|runtime)")


def main(path):
    with open(path, encoding="utf-8") as f:
        found = sorted({m.groups() for line in f if (m := COORDINATE.match(line))})
    if not found:
        sys.exit("no dependencies parsed from " + path)
    queries = [{"package": {"ecosystem": "Maven", "name": f"{g}:{a}"}, "version": v} for g, a, v in found]
    request = urllib.request.Request("https://api.osv.dev/v1/querybatch",
                                     json.dumps({"queries": queries}).encode(),
                                     {"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as response:
        results = json.load(response)["results"]
    ids = {x["id"] for r in results for x in r.get("vulns", [])}
    for i in sorted(ids & ACCEPTED.keys()):
        print(f"accepted {i}: {ACCEPTED[i]}")
    bad = []
    for (g, a, v), r in zip(found, results):
        open_ids = [x["id"] for x in r.get("vulns", []) if x["id"] not in ACCEPTED]
        if open_ids:
            bad.append((g, a, v, open_ids))
    print(f"checked {len(found)} Java runtime dependencies against OSV: {len(bad)} with advisories")
    for g, a, v, ids in bad:
        print(f"  {g}:{a}:{v}  {' '.join(ids)}")
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main(sys.argv[1])
