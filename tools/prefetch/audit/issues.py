#!/usr/bin/env python3
# This file is part of FastBoot.
#
# Licensed under the PolyForm Shield License 1.0.0
# (https://polyformproject.org/licenses/shield/1.0.0).
"""Opens one GitHub issue per new prefetch-audit finding in THIS repository, deduplicated.

    GITHUB_TOKEN=... GITHUB_REPOSITORY=owner/repo python3 -I issues.py findings.json [--dry-run] [--max 15]

Every issue carries the finding's stable key in a hidden marker (<!-- prefetch-audit-key: KEY -->) and the label
`prefetch-audit`. A key that already has an issue, OPEN OR CLOSED, is never filed again: closing an issue after the
allow-list update (or after deciding to ignore it) silences it for good; a different upstream build gets a new key.
Only the GITHUB_TOKEN of the workflow run (issues: write) is used; the only requests are to api.github.com for this
repository's issues and labels.
"""
import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.request

API = "https://api.github.com"
LABEL = "prefetch-audit"
MARK = re.compile(r"<!-- prefetch-audit-key: (\S+) -->")


def call(method, path, token, body=None):
    req = urllib.request.Request(API + path, method=method, data=None if body is None else json.dumps(body).encode(),
                                 headers={"Authorization": f"Bearer {token}", "Accept": "application/vnd.github+json",
                                          "X-GitHub-Api-Version": "2022-11-28", "User-Agent": "fastboot-prefetch-audit"})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, json.loads(r.read() or b"null")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"null")


def existing_keys(repo, token):
    keys = set()
    for page in range(1, 50):
        status, items = call("GET", f"/repos/{repo}/issues?state=all&labels={LABEL}&per_page=100&page={page}", token)
        if status != 200:
            raise RuntimeError(f"listing issues failed: {status} {items}")
        for it in items:
            keys.update(MARK.findall(it.get("body") or ""))
        if len(items) < 100:
            break
    return keys


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("findings")
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--max", type=int, default=15, help="new issues per run at most (the rest wait for the next run)")
    a = ap.parse_args()
    with open(a.findings) as f:
        doc = json.load(f)
    findings = doc["findings"]
    if doc.get("failed"):
        findings = findings + [{"key": "run-failed:" + re.sub(r"[^a-z-]", "", x.split(":")[0]),
                                "title": f"The weekly prefetch audit could not run a check ({x.split(':')[0]})",
                                "body": "Error:\n```\n" + x + "\n```\nIf it repeats, the upstream API or the script changed."}
                               for x in doc["failed"]]
    if a.dry_run:
        for x in findings:
            print(f"would file [{x['key']}] {x['title']}")
        return
    repo, token = os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_TOKEN"]
    status, _ = call("POST", f"/repos/{repo}/labels", token,
                     {"name": LABEL, "color": "c5def5", "description": "weekly prefetch allow-list/pin watch"})
    if status not in (201, 422):  # 422 = exists already
        print(f"warning: could not create the label ({status})", file=sys.stderr)
    have = existing_keys(repo, token)
    filed = skipped = 0
    for x in findings:
        if x["key"] in have:
            skipped += 1
            continue
        if filed >= a.max:
            print(f"cap reached; [{x['key']}] waits for the next run")
            continue
        body = x["body"] + f"\n\n---\nOpened by the weekly `prefetch-audit` workflow.\n<!-- prefetch-audit-key: {x['key']} -->\n"
        status, res = call("POST", f"/repos/{repo}/issues", token,
                           {"title": "Prefetch audit: " + x["title"], "body": body, "labels": [LABEL]})
        if status != 201:
            raise RuntimeError(f"creating an issue failed: {status} {res}")
        have.add(x["key"])
        filed += 1
        print(f"filed #{res['number']} [{x['key']}] {x['title']}")
    print(f"issues: {filed} filed, {skipped} already had an issue (open or closed)")


if __name__ == "__main__":
    main()
