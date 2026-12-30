"""Takes an App Store version out of App Review ("Remove from Review"), so a new build or new
screenshots can go on it. Only the review submission that holds this version is cancelled;
other submissions (such as a product page test's) are left as they are.

Environment: ASC_KEY_ID, ASC_ISSUER_ID, ASC_KEY_P8, BUNDLE_ID, VERSION.
"""
import os
import sys

from asc import app_id, call, step

ACTIVE = {"WAITING_FOR_REVIEW", "IN_REVIEW", "READY_FOR_REVIEW", "UNRESOLVED_ISSUES"}


def main() -> int:
    want = os.environ["VERSION"]
    app = app_id(os.environ["BUNDLE_ID"])
    versions = call("GET", f"/v1/apps/{app}/appStoreVersions?filter[platform]=IOS&filter[versionString]={want}")["data"]
    if not versions:
        print(f"::error::No iOS version {want} in App Store Connect.")
        return 1
    version = versions[0]
    step(f"Version {want}: {version['attributes'].get('appStoreState')}")
    submissions = call("GET", f"/v1/reviewSubmissions?filter[app]={app}&filter[platform]=IOS&limit=20")["data"]
    holding = []
    for submission in submissions:
        state = submission["attributes"].get("state")
        if state not in ACTIVE:
            continue
        items = call("GET", f"/v1/reviewSubmissions/{submission['id']}/items?include=appStoreVersion")["data"]
        kinds = sorted({k for i in items for k, v in (i.get("relationships") or {}).items() if (v.get("data") or None)} - {"reviewSubmission"})
        has_version = any(
            ((i.get("relationships") or {}).get("appStoreVersion") or {}).get("data", {}).get("id") == version["id"]
            for i in items
        )
        step(f"Submission {submission['id'][:8]} ({state}): {', '.join(kinds) or 'no items'}")
        if has_version:
            holding.append((submission, items))
    if not holding:
        print(f"::error::No active review submission holds version {want}.")
        return 1
    for submission, items in holding:
        if len(items) > 1:
            # Cancelling would also pull the other items (e.g. a product page test) out of review.
            print(f"::error::Submission {submission['id'][:8]} holds {len(items)} items, not only version {want}; left as is.")
            return 1
        call("PATCH", f"/v1/reviewSubmissions/{submission['id']}", {"data": {
            "type": "reviewSubmissions", "id": submission["id"], "attributes": {"canceled": True},
        }})
        step(f"Submission {submission['id'][:8]} cancelled: version {want} is out of review")
    return 0


if __name__ == "__main__":
    sys.exit(main())
