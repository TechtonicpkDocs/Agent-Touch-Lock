# Agent Touch Lock — TECHTONICPK

**v1.0.0 — personal tool (no licensing/activation, like Phone Free).**

## Kya karta hai

Jab koi agent (Muse) phone ko andar se control kar raha ho, to bahar ka
(physical) touch lock ho jata hai — jeb ke touch, ghalat tap, kuch nahi
bigaar sakte. Agent ke tap chalte rehte hain.

**Unlock:**
1. Power button do dafa dabayein (OFF phir ON, 1.5 sec ke andar).
2. Volume key dabayein (backup).
3. Agent broadcast se: `am broadcast -a pk.techtonic.touchlock.UNLOCK`
4. Timer — auto-release (default 5 min, setting se 1/2/5/10/30 min).

## Mechanism (phone par verify hona baaqi hai)

Touchscreen evdev node ko `EVIOCGRAB` se grab kiya jata hai — native helper
(`app/src/main/cpp/touchlock-grab.c`, NDK se static build, arm64 + armv7a)
Shizuku shell se chalaya jata hai. Grabbed device ke physical touches sirf
grabbing process ko milte hain (discard kar diye jate hain). Injected taps
(`input tap`, InputManager) physical device se nahi aate, is liye chalte
rehne chahiye. **Yeh phone par abhi prove nahi hua** — app mein
"Test Grab 60s" button hai jo ye prove karta hai (neeche dekhein).

## Safety (hard rules)

- Lock screen / PIN entry khuli ho to lock nahi lagta (warna PIN nahi daal
  sakte). Screen off ho to bhi lock nahi lagta.
- Grab hamesha auto-release hota hai: helper ka apna timeout + app ka timer.
  Helper process mar jaye to kernel khud grab release kar deta hai (fd band).
- Shizuku/kirizuku band ho to lock kaam nahi karta — app saaf bata deta hai.

## Known conflict

Agar phone ka "quickly open camera" gesture ON hai to double-press power se
camera bhi khul sakta hai. Lock phir bhi release hota hai (wahi maqsad hai),
camera sirf upar khul jata hai. App camera gesture ki haalat dikhata hai —
agar ON hai to unlock ke liye volume key istemal karein.

## Test Grab 60s (phone par pehla test)

1. Shizuku/kirizuku Running ho, app ko ijazat mili ho.
2. App kholein, "Test Grab 60s" dabayein.
3. 60 sec ke dauraan screen ko haath se chhoo kar dekhein — **kuch nahi
   hona chahiye** (counter nahi barhna chahiye).
4. Counter khud barhega (har 10 sec mein agent ka injected tap aata hai).
5. 60 sec baad lock khud khul jayega aur summary batayegi:
   - Counter barha = agent ka tap kaam karta hai, grab sirf bahar ka
     touch rokta hai. **Mechanism prove ho gaya.**
   - Counter nahi barha = injected tap bhi ruk gaya — mechanism is phone
     par kaam nahi karta.
6. Test ke dauraan power/volume na dabayein (woh unlock kar dega).

## Agent control (shell se)

```sh
am broadcast -a pk.techtonic.touchlock.LOCK
am broadcast -a pk.techtonic.touchlock.UNLOCK
```

## Build

GitHub Actions only (VM mein APK build nahi hota). Push `main` par hote hi
CI helper ko NDK se compile karta hai, phir `./gradlew assembleDebug`,
phir APK verify karta hai (aapt badging + helper binaries dono ABIs ke liye),
aur artifact upload karta hai: `agent-touch-lock-v1.0.0-debug`.

- Package: `pk.techtonic.touchlock` (debug build: `pk.techtonic.touchlock.debug`)
- minSdk 24, targetSdk 34, versionCode 1, versionName 1.0.0
- Debug key CI ka ephemeral hai — upgrade se pehle purani debug app
  uninstall karein.
- NDK note: NDK 30 `.note.android.ident` mein API 37 likhta hai chahe
  target android24 ho. Android ka linker note API device se nayi ho to
  binary chalane se inkar kar deta hai, is liye CI helper se yeh note
  `llvm-objcopy --remove-section=.note.android.ident` se hata deta hai
  (helper sirf basic libc calls istemal karta hai, API 21 se mojood hain).
  CI readelf se verify karta hai ke note gaya — agar note bach jaye to
  build fail ho jata hai.
