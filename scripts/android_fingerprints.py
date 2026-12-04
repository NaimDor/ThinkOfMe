"""Makes sure Firebase knows the key Google Play signs the app with.

Google re-signs every app installed from Play with its own app signing key. Google sign-in on
Android only works when that key's SHA-1 is registered on the Firebase Android app; without it
the sign-in sheet fails silently. This script:
  1. downloads the APK Play generates for the newest testing/production release and reads the
     certificate it is signed with (the app signing key),
  2. lists the fingerprints on the Firebase Android app and adds the missing SHA-1 / SHA-256.

Environment: PLAY_SERVICE_ACCOUNT_JSON, SERVICE_ACCOUNT (Firebase deploy key JSON), PROJECT
(Firebase project id), optional DRY_RUN=1 (only report).
"""
import glob
import json
import os
import re
import subprocess
import sys
import tempfile
import time

import jwt
import requests

from play import PACKAGE, PlayError, call, step, token as play_token

FIREBASE = "https://firebase.googleapis.com/v1beta1"


def firebase_token() -> str:
    account = json.loads(os.environ["SERVICE_ACCOUNT"])
    now = int(time.time())
    assertion = jwt.encode(
        {"iss": account["client_email"], "scope": "https://www.googleapis.com/auth/cloud-platform",
         "aud": "https://oauth2.googleapis.com/token", "iat": now, "exp": now + 3600},
        account["private_key"], algorithm="RS256",
    )
    response = requests.post("https://oauth2.googleapis.com/token", timeout=60, data={
        "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion": assertion})
    response.raise_for_status()
    return response.json()["access_token"]


def newest_version_code() -> int:
    edit = call("POST", "/edits")["id"]
    try:
        codes = []
        for track in call("GET", f"/edits/{edit}/tracks").get("tracks", []):
            for release in track.get("releases", []):
                codes += [int(c) for c in release.get("versionCodes", [])]
    finally:
        try:
            call("DELETE", f"/edits/{edit}")
        except PlayError:
            pass
    if not codes:
        raise SystemExit("::error::No release on any Play track yet.")
    return max(codes)


def play_signing_fingerprints(version_code: int) -> dict[str, str]:
    apks = call("GET", f"/generatedApks/{version_code}").get("generatedApks", [])
    if not apks:
        raise SystemExit(f"::error::Play has no generated APKs for version {version_code} yet.")
    group = apks[0]
    download = (group.get("generatedUniversalApk") or {}).get("downloadId") \
        or (group.get("generatedSplitApks") or [{}])[0].get("downloadId")
    if not download:
        raise SystemExit(f"::error::No downloadable APK for version {version_code}: {json.dumps(group)[:500]}")
    url = (f"https://androidpublisher.googleapis.com/androidpublisher/v3/applications/{PACKAGE}"
           f"/generatedApks/{version_code}/downloads/{download}:download")
    response = requests.get(url, params={"alt": "media"}, timeout=600,
                            headers={"Authorization": f"Bearer {play_token()}"})
    response.raise_for_status()
    with tempfile.NamedTemporaryFile(suffix=".apk", delete=False) as f:
        f.write(response.content)
        path = f.name
    # Play's APKs carry only v2/v3 signatures (no JAR signature), so use apksigner, not keytool.
    apksigner = sorted(glob.glob(os.path.join(os.environ.get("ANDROID_HOME", ""), "build-tools", "*", "apksigner")))
    if not apksigner:
        raise SystemExit("::error::apksigner not found (ANDROID_HOME/build-tools).")
    out = subprocess.run([apksigner[-1], "verify", "--print-certs", path], capture_output=True, text=True)
    out = out.stdout + out.stderr
    found = {}
    for kind, label in (("SHA1", "SHA-1"), ("SHA256", "SHA-256")):
        # "Signer #1 certificate SHA-1 digest: …", or on newer Play builds
        # "V3.2 Hybrid Classical Signer: (…) certificate SHA-1 digest: …" next to a PQC signer,
        # which Google sign-in doesn't use.
        m = next((re.search(rf"certificate {label} digest:\s*([0-9a-fA-F]+)", line)
                  for line in out.splitlines()
                  if f"certificate {label} digest:" in line and "PQC" not in line), None)
        if m:
            found[kind] = m.group(1).lower()
    if len(found) != 2:
        raise SystemExit(f"::error::Couldn't read the APK certificate:\n{out[:1000]}")
    owner = re.search(r"certificate DN:\s*(.*)", out)
    step(f"Play app signing certificate ({owner.group(1) if owner else '?'}), version {version_code}")
    return found


def main() -> int:
    project = os.environ["PROJECT"]
    dry = os.environ.get("DRY_RUN") == "1"
    version = newest_version_code()
    want = play_signing_fingerprints(version)
    for kind, value in want.items():
        print(f"    {kind}: {value}")

    headers = {"Authorization": f"Bearer {firebase_token()}"}
    apps = requests.get(f"{FIREBASE}/projects/{project}/androidApps", headers=headers, timeout=60)
    apps.raise_for_status()
    app = next((a for a in apps.json().get("apps", []) if a.get("packageName") == PACKAGE), None)
    if not app:
        raise SystemExit(f"::error::No Firebase Android app {PACKAGE} in project {project}.")
    shas = requests.get(f"{FIREBASE}/{app['name']}/sha", headers=headers, timeout=60)
    shas.raise_for_status()
    have = {c["shaHash"].lower() for c in shas.json().get("certificates", [])}
    step(f"Firebase Android app has {len(have)} fingerprint(s)")

    summary = [f"## Android signing fingerprints (version {version})", "",
               "| | Play app signing key | On Firebase |", "|---|---|---|"]
    changed = False
    for kind, cert_type in (("SHA1", "SHA_1"), ("SHA256", "SHA_256")):
        value = want[kind]
        present = value in have
        if not present and not dry:
            r = requests.post(f"{FIREBASE}/{app['name']}/sha", headers=headers, timeout=60,
                              json={"shaHash": value, "certType": cert_type})
            if r.status_code >= 300:
                raise SystemExit(f"::error::Adding {kind} to Firebase failed: {r.status_code} {r.text[:500]}")
            step(f"Added {kind} to Firebase")
            changed = True
        elif present:
            step(f"{kind} already on Firebase")
        summary.append(f"| {kind} | `{value}` | {'yes' if present else ('added' if not dry else 'MISSING')} |")
    summary += ["", "For invite links, `ANDROID_CERT_SHA256` secret = the SHA256 above."]
    if changed:
        summary += ["", "Google sign-in on Play builds should work within a few minutes; no new build needed."]
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as f:
            f.write("\n".join(summary) + "\n")
    print("\n".join(summary))
    return 0


if __name__ == "__main__":
    sys.exit(main())
