# Viora sync and authentication

## Login once, realistically

“Login once” means the user enters credentials during setup and is not prompted on every launch. VTOP sessions can expire independently. Viora solves VTOP's six-character image CAPTCHA locally during re-authentication; interactive challenges such as reCAPTCHA may still make silent login impossible. The app therefore uses this state machine:

```text
Unconfigured -> Authenticating -> Active
                      |             |
                      v             v
                NeedsCaptcha <- SessionExpired
                      |
                      v
                    Active

Active -> LoggedOut (user action; wipe all Viora-local account data)
```

Prefer persisting the authenticated cookie jar. If the session expires, re-authenticate with the stored credentials and local text-CAPTCHA solver. A rejected answer gets a fresh cookie session, CSRF token, and CAPTCHA, with a maximum of four attempts. If an interactive challenge appears, keep cached data readable and show one clear “Session expired—verify to sync” action.

If password retention is required for re-authentication, encrypt it with an app-specific AES-GCM key in Android Keystore, exclude it from backup, redact it from logs, and delete it on logout. A safer setup option is “remember session only,” which may prompt for the password after a long expiry.

Viora uses its own cookie jar and never imports browser cookies. App logout is local: cancel Viora sync work and delete Viora's cookies, credentials, database, and downloads. Do not call VTOP's server-side logout endpoint, because doing so could invalidate other sessions if VTOP links them server-side. Viora cannot override any single-session policy imposed by VTOP itself.

## Automatic recovery after successful setup

SessionManager serializes session checks across foreground and background
graphs. It checks the existing session before using remembered credentials.
An HTTP 404 from one academic resource does not clear the cookie jar. An
unrecognized session page is treated as unavailable, not as proof of either
a valid session or expired credentials.

When a resource reports an authentication error, Viora checks the session
again. If it is still active or successfully restored, Viora retries the
academic reads once. These read retries never replay an assessment upload.

A recoverable outage leaves the last successful timetable visible and queues
at most one unique recovery job. It runs when connected, no sooner than 20
minutes later. Android may delay it. That job does not schedule another retry.
Opening Viora or tapping Sync can try sooner. Normal periodic sync keeps its
own schedule, and logout cancels pending work before clearing local data.

A CAPTCHA that requires the user, a mandatory VTOP account action, or missing
or rejected credentials pauses automatic recovery. Viora keeps the configured
dashboard and cached data visible and asks the user to verify or sign in.
Neither retry nor recovery changes the user's credential-storage choice.

## Foreground sync

Cold starts and user refreshes check VTOP while keeping the cached dashboard available. Fetch independent resources concurrently with a small cap; serialize calls that share CSRF/session state.

Suggested priority:

1. Validate session and active semester.
2. Today/timetable, attendance, DAs, exams, messages.
3. Marks, grades, calendar.
4. Course-page metadata. Download material bodies only on demand.

Each resource commits independently in a Room transaction. One broken VTOP page must not erase good cached data or fail the entire dashboard.

## Background sync

Use unique periodic WorkManager work with network and battery constraints. Android periodic work has a minimum interval and is not exact; use a conservative cadence such as 4–6 hours, plus app-open sync. Keep the one-time recovery job separate from the periodic schedule and do not repeat it on failure.

Notifications are change-driven: compare the new snapshot with the last committed snapshot, write a durable ledger entry, then notify once. Never infer “new DA” merely because a parser temporarily returned an empty page.

## Scraper resilience

- Detect login/session-timeout HTML before parsing feature pages.
- Validate semantic invariants (nonblank course IDs, plausible dates/counts).
- Keep selector fallbacks local to versioned parsers.
- Save only redacted diagnostic fingerprints in release builds.
- Remote parser changes ship through signed app updates, not downloaded executable code.
- Rate-limit calls and identify the app honestly where VTOP policy allows.

## Threat model highlights

- Device theft: secrets encrypted at rest.
- Malicious backup: credentials/cookies excluded from Android backup.
- Logs/crash reports: centralized redaction; academic payloads disabled by default.
- MITM: normal platform certificate validation; no trust-all client.
- Rooted device: warn that hardware-backed protection cannot guarantee secrecy.
- Supply chain: dependency locking, secret scanning, signed release builds.
