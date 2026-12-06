"""Read-only: where the app stands in both stores. Prints to the job summary.

App Store: each iOS version's state, its build, release type, and open review submissions.
Google Play: each track's releases (version codes, status, rollout).
Environment: ASC_KEY_ID, ASC_ISSUER_ID, ASC_KEY_P8, BUNDLE_ID, PLAY_SERVICE_ACCOUNT_JSON (each part
is skipped when its keys are missing).
"""
import os
import sys

lines: list[str] = []


def app_store() -> None:
    from asc import app_id, call
    app = app_id(os.environ["BUNDLE_ID"])
    lines.append("## App Store\n\n| Version | State | Build | Release |\n|---|---|---|---|")
    versions = call("GET", f"/v1/apps/{app}/appStoreVersions?filter[platform]=IOS&limit=5")["data"]
    for v in versions:
        a = v["attributes"]
        build = (call("GET", f"/v1/appStoreVersions/{v['id']}/build").get("data") or {}).get("attributes", {})
        lines.append(f"| {a.get('versionString')} | {a.get('appStoreState') or a.get('appVersionState')} | "
                     f"{build.get('version', '—')} | {a.get('releaseType', '—')} |")
    subs = call("GET", f"/v1/reviewSubmissions?filter[app]={app}&filter[platform]=IOS&limit=5")["data"]
    if subs:
        lines.append("\nReview submissions: " + ", ".join(
            f"{s['attributes'].get('state')} ({(s['attributes'].get('submittedDate') or '')[:10]})" for s in subs))


def play() -> None:
    from play import call
    edit = call("POST", "/edits")["id"]
    try:
        tracks = call("GET", f"/edits/{edit}/tracks").get("tracks", [])
    finally:
        call("DELETE", f"/edits/{edit}")
    names = {"alpha": "Closed testing", "beta": "Open testing", "internal": "Internal testing", "production": "Production"}
    lines.append("\n## Google Play\n\n| Track | Release | Version codes | Status |\n|---|---|---|---|")
    for track in tracks:
        for r in track.get("releases", []) or [{}]:
            fraction = f" {r['userFraction']:.0%}" if r.get("userFraction") else ""
            lines.append(f"| {names.get(track['track'], track['track'])} | {r.get('name', '—')} | "
                         f"{', '.join(r.get('versionCodes', [])) or '—'} | {r.get('status', '—')}{fraction} |")


def main() -> int:
    failed = False
    for name, part, keys in (("App Store", app_store, ["ASC_KEY_P8"]), ("Google Play", play, ["PLAY_SERVICE_ACCOUNT_JSON"])):
        if not all(os.environ.get(k) for k in keys):
            lines.append(f"\n{name}: keys not configured, skipped.")
            continue
        try:
            part()
        except Exception as error:  # report and continue with the other store
            failed = True
            lines.append(f"\n{name}: couldn't read the status: {error}")
    text = "\n".join(lines) + "\n"
    print(text)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as f:
            f.write(text)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
