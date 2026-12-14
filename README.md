# Agent Touch Lock — TECHTONICPK

**v1.4.0 — personal tool (no licensing/activation, like Phone Free).**

## What it does

While an agent (Muse) controls the phone from inside, physical touch is
locked — pocket touches and accidental taps cannot disturb anything. The
agent's injected taps keep working.

**Unlock works in only two ways** (v1.2.0 user order):

1. The auto-release timer ends (presets 15 seconds to 120 minutes, or a
   manual value of 1–180 minutes; unlimited is not allowed — long cartoon
   movies are covered).
2. Triple-press the power button (three quick presses; v1.4.0 user order —
   the old double-press unlock is removed).

**Delayed lock (v1.4.0):** choose a grace time (1/2/5/10 minutes); touch
keeps working, then disables itself automatically for the chosen lock
duration. Triple-press power during the grace time to cancel.

Volume, manual-button and broadcast unlock are disabled. **Lock and Hide**
locks the touch, then brings the previous app (or a user-chosen app:
Playit, YouTube, Facebook, WhatsApp) forward while touch stays locked. A
watchdog re-engages the grab if the helper dies during a lock, and the
screen is kept awake so the pattern screen does not appear.

## Language (v1.3.0)

Professional English by default on a fresh install; a top toggle switches
to professional Urdu (script, RTL, embedded Jameel Noori Nastaleeq subset
font). The choice is stored in preferences and survives restarts and
updates. All UI labels, dialogs, toasts, notifications and error messages
come from string resources (`res/values/strings.xml` for English,
`res/values-ur/strings.xml` for Urdu) — the two languages are never mixed
on a screen. Switching language recreates only the activity; an active
lock, its timer and the foreground service are not disturbed.

## Mechanism

The touchscreen evdev node is grabbed with `EVIOCGRAB` by a native helper
(`app/src/main/cpp/touchlock-grab.c`, static NDK build for arm64 + armv7a)
run as shell via Shizuku/kirizuku. A grabbed device delivers physical
touches only to the grabbing process, which discards them. Injected taps
(`input tap`, InputManager) do not come from the physical device, so they
keep working. The in-app "Test Grab 60s" button verifies this on the
phone.

## Safety (hard rules)

- No lock while the lock screen / PIN entry is showing, or while the
  screen is off.
- The grab always auto-releases: the helper's own timeout plus the app
  timer. If the helper process dies, the kernel releases the grab itself
  (fd closed).
- If Shizuku/kirizuku is off or permission is missing, locking does not
  work and the app says so clearly.

## Known conflict

If the phone's "quickly open camera" gesture is ON, double-pressing power
may also open the camera. The lock still releases (that is the point);
the camera simply opens on top. The app shows the gesture state.

## Test Grab 60s (first test on the phone)

1. Shizuku/kirizuku running, permission granted to this app.
2. Open the app, press "Test Grab 60s — check first".
3. During the 60 seconds, touch the screen by hand — **nothing should
   happen** (the counter must not rise from a hand tap).
4. The counter rises on its own (the agent's injected tap every
   10 seconds).
5. After 60 seconds the lock releases itself and the summary reports:
   - Counter rose = the agent's tap works, the grab blocks only physical
     touch. **Mechanism proven.**
   - Counter did not rise = the injected tap was also blocked — the
     mechanism does not work on this phone.
6. Do not press power during the test (that unlocks).

## Agent control (from shell)

```sh
am broadcast -a pk.techtonic.touchlock.LOCK
```

(The UNLOCK broadcast is disabled by design since v1.2.0.)

## Build

GitHub Actions only (no APK build on the VM). A push to `main` compiles
the helper with the NDK, runs `./gradlew assembleDebug`, verifies the APK
(aapt badging, apksigner certificate, helper binaries for both ABIs
stored uncompressed, Nastaleeq font subset present) and uploads the
artifact `agent-touch-lock-v1.4.0-debug`.

- Package: `pk.techtonic.touchlock` (debug build:
  `pk.techtonic.touchlock.debug`)
- minSdk 24, targetSdk 34, versionCode 10, versionName 1.4.0
- **Fixed signing (v1.3.0):** builds are signed with the fixed TECHTONICPK
  keystore, decoded in CI from GitHub secrets
  (`TECHTONICPK_KEYSTORE_BASE64`, `TECHTONICPK_KEYSTORE_PASSWORD`,
  `TECHTONICPK_KEY_ALIAS`, `TECHTONICPK_KEY_PASSWORD`) into
  `$RUNNER_TEMP` and passed to Gradle via environment variables. The
  keystore is never committed. If a secret is missing, the build fails —
  there is no fallback to the ephemeral CI debug key. Updates therefore
  install over the previous version. Note: v1.2.2 and earlier were signed
  with ephemeral CI debug keys, so installing v1.3.0 over them requires
  one final uninstall of the old app first; from v1.3.0 onward,
  update-over-install works.
- NDK note: NDK 30 writes `.note.android.ident` as API 37 even with an
  android24 target. Android's linker refuses a binary whose note API is
  newer than the device, so CI strips the note from the helper with
  `llvm-objcopy --remove-section=.note.android.ident` (the helper uses
  only basic libc calls that exist since API 21). CI verifies with
  readelf that the note is gone — if it survives, the build fails.
