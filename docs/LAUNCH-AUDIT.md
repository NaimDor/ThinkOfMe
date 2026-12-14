# Pre-launch audit (December 2026)

A review of both apps, the backend and the store setup, one week before the planned launch.

## 1. What blocks a launch next week

### iOS: second "Information Needed" (Dec 13): tracking prompt
Apple (iPad, iPadOS 27.2.1) couldn't find the App Tracking Transparency prompt. The app asked
at launch, before it was active, and iOS silently skipped it. Fixed in build 1801: the app now
waits until it is active and asks again on return until answered. Build 1801 was resubmitted on
Dec 14. Apple also wants a screen recording from a real device showing the prompt (reply in App
Store Connect, and add it to the App Review notes).

### iOS: the App Store review is stuck (resolved Dec 6)
**Update:** build 1601, with all the fixes below, was attached to 1.0 and resubmitted. The
review state is now **Waiting for Review**. The submit workflow marks the returned items
resolved before it resubmits.

`Store status` shows version 1.0 as **REJECTED**, with its review submission in
**UNRESOLVED_ISSUES** since Nov 24. That is Apple's "Guideline 2.1, Information Needed" question
about invite codes. Answering in App Store Connect doesn't restart the review: the submission
also has to be **resubmitted**.

Recommended order (about an hour, mostly CI):
1. **TestFlight**: build a new version with this week's fixes (privacy manifest, prices,
   account deletion). Check it quickly on your iPhone.
2. **App Store listing**: attaches the newest build to 1.0 and pushes the updated review
   notes, which now explain invite codes.
3. **App Store submit** with `confirm: SUBMIT`. It now resubmits the existing submission.
   Or press **Resubmit to App Review** in App Store Connect.

Faster alternative: resubmit build 1501 as it is now. This week's fixes then ship in 1.0.1.

### Android: Google Play won't allow production for at least 2–3 weeks
New personal developer accounts need **12+ testers opted in to the closed test for 14 days in
a row** before they can apply for production. Google then reviews that application, which takes
up to about a week. The closed test is live (latest build 1082, Dec 8), but the tester list isn't filled yet.
**Add the 12+ testers today**: the 14 days only start counting then.
Realistic plan: launch on iPhone first, and on Android when production access comes through.

## 2. Fixed this week (in the code, pushed)

| Fix | Where | Goes live with |
|---|---|---|
| Google sign-in on Play builds did nothing: Play's app signing key was missing in Firebase. Added (SHA-1 + SHA-256). New **Android fingerprints** workflow | Firebase | already live |
| **Crash**: a screen showing something the server stops allowing (a wish deleted or unshared while open, someone leaving a circle) crashed the app | Android 1071 |
| A field of an unexpected type in someone's profile or wish could crash everyone who sees it | Android 1071 |
| Sign-in failures are now reported to Crashlytics (the silent Google failure would have shown up) | Android 1071 |
| Prices: "1,299" was saved as 1.299 and "1,299.90" was dropped. Thousands separators, currency signs and Arabic digits are now handled | both apps | iOS 1601, Android 1071 |
| A huge price could crash iOS while formatting | iOS 1601 |
| Delete account showed no progress and failed silently (e.g. offline) | both apps | iOS 1601, Android 1071 |
| Closing Google's sign-in sheet showed "Something went wrong" | iOS 1601 |
| Missing **privacy manifest** (PrivacyInfo.xcprivacy), which Apple requires for UserDefaults | iOS 1601 |
| A reservation stayed "taken" forever when its buyer left the circle or lost access to the wish | backend | deployed Dec 6 |
| Rules: profile, claim and date fields are type-checked; a date can only be about you or someone in your circles (that person gets reminders) | backend | deployed Dec 6 |
| New read-only workflows: **Store status** (both stores) and a website check in **Diagnose backend** | CI | ready |

### Polish pass (Dec 8): in TestFlight build 1701 and Android closed-testing build 1082; backend and website deployed Dec 8

| Fix | Where |
|---|---|
| Dates follow each language: "Saturday, November 28" in the US, the Hebrew month prefix (28 בנובמבר), and Arabic dates use the same digits as the app's counts (they were mixed). The countdown number matches too | Android (iOS already did) |
| A product name read from a photo could be longer than a wish title allows: Android then wouldn't let you edit the title at all and Save stayed disabled. Filled-in text is clipped, and the server trims photo titles to 140 | both apps, backend |
| Text fields stop at the length the server accepts (names, circle names, title, store, note, date title). iOS had no limits, so a long note or name made the save fail | iOS (Android had most) |
| Saving with no connection spun forever (Firestore only confirms once online). Saves now wait up to 5 seconds, then carry on; the change shows at once and is sent when the connection is back. Reservations still wait for the server | both apps |
| A wrapped wish without a photo showed the placeholder gift icon peeking out behind the ribbon | both apps |
| Photos fade in instead of popping in | both apps |
| The countdown ring's number stays inside the ring at large system text sizes | both apps |
| After a night in the background, "12 days left", the date line and the greeting stayed a day behind until something changed | iOS (Android already refreshed) |
| Error alerts had an English "OK" button in every language | iOS |
| Failed date and settings saves were dropped silently; now reported to Crashlytics | both apps |
| After signing out, the phone kept getting that account's reminders and gift updates (on a shared phone, the next person would see who reserved what). Sign-out now takes the phone off the account first, with a spinner | both apps |
| Photos downloaded again every time a screen came back (scrolling back, reopening a person), flashing the gift icon. They now load once, are kept in memory and on disk, and are decoded at the size shown (smoother scrolling, less memory) | iOS (Android already cached) |
| A product photo with a transparent background showed the gift icon through it | both apps |
| A double tap on "Create circle" could make two circles | Android (iOS closes the sheet on the first tap) |
| When an invite link, rename, leave, reservation, "I got this" or delete failed (e.g. no connection), the button just stopped. Now "Something went wrong. Please try again." | Android (iOS already showed it) |
| Joining from an invite that failed showed nothing | both apps |
| Invite links show a preview card (title, description, app icon) in WhatsApp, iMessage etc.; website pages have the app icon | website: deployed Dec 8 |
| A notification that arrives while the app is open now also stays in Notification Center | iOS |
| Reminder notifications say the days in each language's grammar: בעוד יומיים, بعد ٧ أيام, через 21 день, "tomorrow" (they read "2 ימים", "7 يوم", "21 дн.") | backend: deployed Dec 8 |
| When you tap "I got this", the person who bought it got "A wish you're getting was updated… take a look before you buy". Now: "A wish you're getting was received: Maya got …" | backend: deployed Dec 8 |

## 3. What you need to do

Done: iOS resubmitted (Dec 6). On Dec 8 the GitHub secret `ANDROID_CERT_SHA256` (Play's
signing key) was added and **Deploy backend** ran. The backend fixes above are live, and
Google's Digital Asset Links check reports the Android app as linked, so invite links open it.
TestFlight build 1701 and Google Play closed-testing build 1082 were uploaded the same day.

1. **Add 12+ testers** to Play closed testing (section 1).
2. **Test on real phones**, ideally with two accounts:
   - Android: Google sign-in on the Play build.
   - iPhone: a push notification arrives. Reserve a gift with account B, then edit that wish
     with account A; B should get "something changed". This checks that the APNs key is set in
     Firebase, which can't be checked from here.
   - Invite: create one on the iPhone, open the link on Android and join. Android checks the
     link file when the app is installed or updated, so use build 1082 or later from Play.
   - Type a price like `1,299` and check it shows as 1,299.

## 4. Strongly recommended before launch (settings, ~30 minutes)

- **Anthropic console → Limits**: set a monthly spend limit. Photo and link reading have
  per-user daily caps, but no overall cap.
- **Google Cloud → Billing → Budgets**: a budget alert (e.g. $25/month) on the Firebase project.
- **Firestore backups**: turn on daily backups (Firebase console → Firestore → Disaster
  recovery), or ask me to add it to the deploy.
- **App Check**: register both apps (Play Integrity, App Attest) in Firebase. I then switch
  on enforcement, so only the real apps can call the server.

## 5. Later (v1.0.1+)

- Sign in with Apple token revocation on account deletion (Apple guideline 5.1.1(v)). Reviewers
  rarely check it; it needs the Apple key configured in Firebase.
- iOS Share Extension (B2), Remote Config kill switch for ads (B6), staging project (B9).

## 6. Checked and fine

- Backend: all 8 functions reachable; no errors in the backend logs for the past 7 days.
- Website: privacy, terms, support and invite pages; Apple app-link file; `app-ads.txt`.
- Surprise guarantee: rules and tests; owners can never read claims.
- Invite codes: expiry, use limits, unguessable codes; joining works after sign-in on both apps.
- AI calls: per-user daily limits, image size limit, server-side key only.
- Notification permission requested on both platforms; Android channels exist.
- Photos are downscaled before upload (1600 px) on both apps.
- iOS listeners ignore refused updates (no crash there).
