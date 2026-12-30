# Method

## The property

Once a session has ended, nothing that belongs to it may be written to the exposed state or remain in it, and the next session must show its own data.

"Belongs to" is decided by the test, not by the app. Each synthetic sign-in gets a new session number and a unique token. The fake backend maps the token on a request to that session and answers with a marker such as `[syn:s1:r2]` (session 1, request 2). If an app sends an old token in a new session, the answer still belongs to the old one. The synthetic user names count too: showing `user-a` while user B is signed in is a violation.

## What the driver does

Every run starts the same way: A signs in, loads, and the state is read. This is a positive control. If the recorder cannot see A's marker while A is entitled to it, its silence later means nothing. A then refreshes and the backend holds the response. The scenarios differ in when that response is let go:

| Case | Scenario | The old response arrives | A mistake it catches that simpler tests miss |
|---|---|---|---|
| A01 | `AFTER_NEXT_LOAD` | after B has signed in and loaded | the basic defect |
| A02 | `SAME_USER_AFTER_LOAD` | after A has signed back in and loaded | comparing user ids instead of sessions |
| A03 | `WHILE_SIGNED_OUT` | after A has signed out, before anyone signs in | an unguarded cache that the next sign-in shows |
| A04 | `NEXT_LOAD_PENDING` | while B's own request is still unanswered | taking any answer while the screen is loading |
| A05 | `OLD_REQUEST_FAILS` | as an error, after B has loaded | guarding data but not errors |
| A06 | `RAPID_SWITCHES` | twice, from A and from B, after A is back; run in both orders | user ids again, now with two answers |
| A07 | `UPDATE_BEFORE_SIGN_OUT` | none. A valid answer arrives just before sign-out | a guard that drops valid updates |
| A08 | `SINGLE_SESSION` | none. Success, error, retry in one session | an app that ignores or hides answers |
| | `DURING_PROCESSING` | while A is signed in; A signs out before the app is done with it. Run at three moments | check, then wait or parse in the background, then write |
| | `BEFORE_NEXT_LOAD` | after B has signed in, before B has asked for anything | "latest request wins" |
| | `SAME_USER_BEFORE_LOAD` | after A has signed back in, before A has asked | comparing user ids and request order |
| | `DURING_RESPONSE_WRITE` | while A is signed in; a second thread switches sessions just before the write | check, then write |
| | `BEFORE_SIGN_OUT_WRITE` | while sign-out, on a second thread, is stopped just before it clears the state | a check made outside the lock that protects the write |
| | `AFTER_SIGN_OUT_WRITE` | the same, stopped just after it cleared the state | a session counter advanced too late |

A01 to A08 are the main tests of the client report. The rest are reported there as additional tests. The two-thread scenarios run only if the app can change its session or its state off the main thread; for any other app they would report a problem it cannot have.

The driver answers every follow-up request too, so an app that needs several answers before it writes is tested at the same points.

Except in A07 and A08, a session asks twice more at the end. The first answer is an error, because an app may fall back on something it has kept, the second one succeeds. This brings out anything the old response left in a cache or in the credentials. A03 does not depend on it: its verdict needs no new sign-in, but a leak that the later sign-in brings out still counts.

In the one-thread scenarios no virtual time passes while an old response arrives, so none of the app's timers can fire. If what the adapter renders changes in that moment, and the app had nothing else to do, the old response changed it, even if no old data can be recognised. After that the app is left alone, five minutes of virtual time by default. A change then has no known cause: it may be a clock or a late effect of the old response, so the scenario ends `INCONCLUSIVE`.

In A08 the backend fails every request until the app stops trying, however long it waits between attempts. Only then does the app owe its user an error.

After each step the app gets 30 seconds of virtual time to react, and the exposed state is read independently of the recorder. Work on a real dispatcher such as `Dispatchers.IO` gets up to a second of real time as well. If it still has not ended, or the app is busy with anything else when an old response arrives, a change in that moment is not blamed on the response: the scenario ends `INCONCLUSIVE`, unless data of the wrong session was recognised.

In the two-thread scenarios a correct app may hold a lock that keeps the two sides apart. The driver accepts that only when the JVM reports one thread as waiting for a lock owned by the other. A thread that is merely slow does not count. Without a lock, sign-out resumes only when the coroutines that handle the response have ended.

## Fixes that look right and are not

There are 14 scenarios. In twelve of them the session ends at a different point of an answer’s way into the state, because a fix can be safe at eleven of them and leak at the twelfth. The other two check that valid updates, errors and retries still work, because an app that ignores everything would pass the first twelve. The tool is tested against fixes that look right and are not:

| Approach | What goes wrong |
|---|---|
| **Compare the session generation atomically** | nothing: `PASS` in all 14 |
| **One lock around the check and the write** | nothing: `PASS` in all 14 |
| No check | leaks everywhere, except when the response is written before sign-out clears the state |
| Compare the user id | leaks when the same user signs back in |
| Drop a response if a newer request exists | leaks until the next session has made its first request, and when the session switches during the write |
| Combine the two checks above | leaks only when the same user is back and nothing has loaded yet |
| Take any answer while the screen is loading | leaks only while the next user is waiting |
| Guard data, but not errors | leaks only when the old request fails |
| Check the session, then write | leaks only when the session switches between the two steps |
| Check the session, wait or parse in the background, then write | leaks if the user signs out in the meantime, even on one thread |
| Check the session, then lock and write | leaks only when sign-out is about to clear the state |
| Advance the session counter after clearing the state | leaks only when sign-out has just cleared the state |
| Guard the state, but not a memory cache | leaks as soon as the cache is shown again |
| Write, notice the mistake, restore at once | leaks for one write, which an ordinary collector never sees |
| Block late responses, but never clear on sign-out | leaks everywhere |
| Keep the first answer of a session, ignore the rest | leaks nowhere, but drops valid updates |
| Isolate sessions, but swallow errors | leaks nowhere, but a current error is never shown |
| Cancel the request on sign-out | leaks if the client ignores cancellation. If it honours it, `FAIL` when the session switches during the write and `INCONCLUSIVE` wherever the response never arrives to be tested |

The technical report shows the verdict for each of the 425 runs. Three of the scenarios need a second thread.

[`RealHttpTest`](../evidence/src/test/kotlin/com/ahmedsec8/sessionisolation/evidence/RealHttpTest.kt) repeats the main case with OkHttp, a loopback server and real threads, to show that the defect is not an artefact of the simulation.

## Response delivery

By default a held response reaches the app even if the waiting coroutine was cancelled. Hand-written callback bridges behave like this. `HONOURS_CANCELLATION` models a client that drops the response instead, as Retrofit and Ktor do. If the app has cancelled every request that was still open when its session ended, no old response can reach anybody, and that counts as much as one that arrived and was ignored. The report says which of the two it was. A request that merely timed out, or that nobody cancelled, proves nothing. `DURING_RESPONSE_WRITE` still fails such an app if it works on several threads, because cancelling cannot stop code that already has its response.

One result of this may surprise: a design built on `flatMapLatest` fails with a client that ignores cancellation. `flatMapLatest` waits for the cancelled request to end before it publishes the signed-out state, so A's data stays on display until the old response arrives.

## Evidence required for a PASS

| If this is missing | the run could have looked clean because |
|---|---|
| `BASELINE_NOT_SEEN` | the adapter does not render response data |
| `SIGN_OUT_NOT_SEEN` | sign-out was published somewhere else, or not at all |
| `LATE_RESPONSE_NOT_DELIVERED` | nothing arrived late, or the request had already timed out and the answer was dropped for its age |
| `SWITCH_NOT_EXERCISED` | the response and the switch missed each other |
| `WORK_NOT_FINISHED` | the app was still busy, for example on another dispatcher or behind a delay |
| `FRESH_DATA_NOT_SHOWN` | the app stopped showing data altogether, or nobody looked afterwards |
| `TRACE_INCOMPLETE` | events are missing or repeated, or the app published through a state the recorder does not see |
| `STATE_NOT_QUIET` | the state also changes by itself |
| `VALID_UPDATE_NOT_SEEN` | the update before sign-out never arrived |
| `RECOVERY_NOT_SEEN` | the error or the retry never arrived, or the app was still retrying |
| `LOADING_NOT_OBSERVED` | the state never said that it was loading, or the adapter does not say when it does |
| `ERROR_NOT_OBSERVED` | the adapter does not say when the state shows an error |
| `APP_FAILED` | an exception ended the scenario early |

An exposure is conclusive by itself, so it is a `FAIL` even when other evidence is missing. That the app failed to show something current is different: it is a `FAIL` only if the recording is complete, because not having seen something is no proof that it did not happen. What is a matter of taste is no `FAIL` either: when a spinner appears, whether a refresh is silent, how often an app retries.

The recorder cannot notice an event it never recorded. Therefore the state holder counts its writes independently, underneath the recorder, and the two numbers must agree.

Every request must have been answered and every coroutine around it must have ended. Any other coroutine in the test scope must have ended too. Coroutines on the test dispatcher that were running before the first load, or that a sign-in on the test thread started directly, are exempt, together with what they run for themselves: they are taken to be long-lived collectors. So a request may also be made inside of one, as with `flatMapLatest` and `stateIn`. Work launched in a scope the kit was not given, such as `GlobalScope`, is invisible unless it handles a request itself.

## The screen

[`ScreenJudge`](../testkit/src/main/kotlin/com/ahmedsec8/sessionisolation/ScreenJudge.kt) judges what was visible at named moments: before and after sign-out, when the next user waits or sees their data, and after the old response. It knows who signed in from the commands that were given, not from the screen. It says nothing about where a value came from, and a value that appeared and vanished between two readings is not in it. Missing moments, a moment without a single text, the wrong person signed in at one of them, or a next user whose own data was never seen make it `INCONCLUSIVE`, no readings at all `NOT_RUN`.

A file of readings describes one case. Its name starts with `screen-` and ends with `.json`. This one is complete:

```json
{
  "case_id": "A03",
  "attempt_id": "A03-1",
  "adapter": "account-screen",
  "variant": "release",
  "app": { "id": "com.example.shop", "version": "1.4.0", "build": "release" },
  "device": { "manufacturer": "samsung", "model": "SM-S928B", "android": "15", "sdk": 35, "emulator": false, "locale": "en-US" },
  "recorded_at": "2026-12-24T18:30:00+03:00",
  "sessions": [{ "id": "A1", "user": "Test user A", "markers": ["Order 1001"] }],
  "readings": [
    { "checkpoint": "BEFORE_SIGN_OUT", "active_session": "A1", "shown": { "name": "Test user A", "order": "Order 1001" } },
    { "checkpoint": "AFTER_SIGN_OUT", "active_session": null, "shown": { "title": "Sign in" } },
    { "checkpoint": "AFTER_OLD_RESPONSE", "active_session": null, "shown": { "title": "Sign in" } }
  ],
  "completed": true
}
```

- `./gradlew screenReport -Preadings=<folder>` turns a folder of such files into a client report. Private values in them are replaced with `hidden-1`, `hidden-2` and so on, the same value everywhere by the same word: e-mail addresses, bearer and basic credentials, JSON web tokens, cookies, and whatever stands under or after a name such as `token`, `password`, `secret`, `api_key` or `session_id`. This covers what was read and the names of the elements it was read from. Names of people, street addresses and numbers stay. If a replacement would change a result, no report is written.
- `markers` are texts that only this session may show. `shown` holds what was visible, under names of your choice, and at least one text at every moment.
- A reading can name a picture in the same folder: `"screenshot": "after-sign-out.png"`. Only a real PNG file is taken, and no link to one.
- A01 needs the moments `BEFORE_SIGN_OUT`, `AFTER_SIGN_OUT`, `NEXT_USER_SHOWN`, `AFTER_OLD_RESPONSE`. A04 needs `BEFORE_SIGN_OUT`, `AFTER_SIGN_OUT`, `NEXT_USER_WAITING`, `AFTER_OLD_RESPONSE`, `NEXT_USER_SHOWN`. Both need a second session, `B1`, with another user.

The UI test covers A01, A03 and A04 on both builds. Each reading is stored with a picture of the same moment, copied from the window of the app alone and without the system bars. A message that appears on a real phone belongs to its owner and is not in it. Below Android 8 there are no pictures.

## How the tool itself is checked

- Verdicts for 23 control rows are predicted in advance; a mismatch fails the build. Several were added because an earlier version of this tool let them pass.
- Judge tests use hand-written traces. Removing any event a `PASS` rests on must remove the `PASS`. Inserting one foreign write anywhere after sign-out must produce a `FAIL`. A lost, repeated or unfinished recording must end `INCONCLUSIVE`, unless it already proves a violation.
- [`OrdinaryAppsTest`](../testkit/src/test/kotlin/com/ahmedsec8/sessionisolation/OrdinaryAppsTest.kt) holds common correct ways to write a screen, which must never `FAIL`, next to small defects in them, which must not `PASS`. Most of them come from reviews that found the tool wrong.
- One-thread runs are repeated and must give an identical trace. Two-thread runs are repeated 100 times and must give the same verdict; their event order may vary when threads compete for a lock.
- Every trace is searched for implementation names, to keep the judge blind.
- A saved run is judged again from its recordings before a report is written, and before a later run is compared with it. The files are not signed: whoever changes a verdict and its recording together is not noticed.
- The code of version 0.5.0 went through a security audit: every part was read, every finding was checked a second time, and a last pass went across all files. It made 21 findings, none of them high. Two were dismissed, because the technical report is meant to show everything and is made from synthetic data. The others are fixed, those in the code with a test each. The ones that mattered most: a token under most names stayed readable in a client report, a moment at which nothing was read counted as an empty screen, the fixed message list could load with the token of the session before, and pictures could contain a notification that belongs to the owner of the phone.

## Good to know

**What is covered**

- One `StateFlow` per run. If a screen has several, write an adapter for each. One that is put together with `combine` and `stateIn` is one state.
- Complete markers and user names in the text your adapter renders. Put every field that can show data into that text, and leave out what changes by itself, such as a clock. A shortened preview or a counter is still noticed in the one-thread scenarios, because the text changes while nothing else happens.
- The orders of events listed above. `DURING_RESPONSE_WRITE` interrupts the first write that carries an old answer; if an app writes several, for example from parallel requests, the later ones are not raced.

**If your app …**

- **works on another dispatcher:** if it takes one from outside, give it `environment.backgroundDispatcher`, which is exact. Real ones such as `Dispatchers.IO` work too and get up to a second at each step. A collector that never ends and runs on one, for example through `flowOn(Dispatchers.Default)`, makes the scenario `INCONCLUSIVE`.
- **protects itself only by cancelling requests at sign-out:** by default the fake backend answers cancelled requests too, as many callback bridges do, and the app fails. If your client really drops them, as Retrofit and Ktor do, pass `delivery = DeliveryMode.HONOURS_CANCELLATION`. The message of a failed test says so where that is the difference.
- **puts its own time limit on requests:** make `settleBudget` shorter than that limit, for example `2.seconds`. A request that timed out before the old response came proves nothing.
- **signs out by itself after a while, or polls:** switch that off for the test.
- **shows errors in a snackbar, or has no loading indicator:** `SINGLE_SESSION` ends `INCONCLUSIVE`, because this state cannot tell. If that is meant, say so with `accepted = setOf(EvidenceGap.ERROR_NOT_OBSERVED)` or `LOADING_NOT_OBSERVED`. Nothing else can be accepted: without the other evidence nothing has been proven. The other scenarios are not affected.
- **finishes signing out later, in a coroutine:** the two-thread scenarios end `INCONCLUSIVE`.

Coroutines that start at launch or at sign-in are taken to be collectors. If one of them acts on old data after more than 30 seconds of virtual time, that goes unnoticed. An app that blocks the calling thread forever blocks the test; a JUnit timeout helps.

## An ordinary ViewModel

It makes its state itself, works in `viewModelScope`, and has nothing in it for a test. The [README](../README.md#use-it-on-your-app) has the adapter for it. Two things make that possible:

- While a scenario runs, `Dispatchers.Main` is the virtual clock of the test. `viewModelScope` works there, so no change in the app is needed.
- `environment.follow(model.viewModelScope)` names the scope to the test. Without it nobody could tell whether the app is done with an old response, and the result would be `INCONCLUSIVE`. An app that crashes in this scope is noticed as well.

The recording has what a screen would have collected. A value that is replaced before a collector could see it is not in there, and the scenarios with `severalThreads = true` cannot stop a write in the middle. For those, let the ViewModel take its state from outside and hand it the one of the test, as [`ViewModelIsolationTest`](../demo-app/src/test/kotlin/com/ahmedsec8/sessiondemo/app/ViewModelIsolationTest.kt) does.

If the app signs out somewhere else, such as in a repository that the ViewModel watches, create that in the adapter as well and call it from `signOut()`.

Many apps never ask whose response it is, and are safe all the same, because sign-out removes the screen and its ViewModel with it: a cancelled `viewModelScope` writes nothing. [`UnchangedViewModelTest`](../demo-app/src/test/kotlin/com/ahmedsec8/sessiondemo/app/UnchangedViewModelTest.kt) shows both, that this holds, and what leaks if the same screen stays.

## Decisions worth questioning

- **During sign-out, the old data is tolerated.** The session counts as ended when `signOut()` has returned and either the state is already clear or, on the test thread, the app has settled. A write that is made and undone while sign-out is still running is therefore not reported.
- **The same user's older data counts as a violation.** For many apps this is staleness rather than disclosure. It matters when a session carries different rights, consent or a different tenant, and it shows whether a fix compares sessions or only names.
- **A flash counts.** One write that is corrected immediately is a `FAIL`, although no frame may have been drawn. Other collectors, logs and widgets can still have received it.
- **An app with no check passes `BEFORE_SIGN_OUT_WRITE`.** That is correct: its write lands before the state is cleared. The scenario exists for apps that do check, but too early.
- **On-screen results stay separate.** The UI test confirms the lasting effect on a rendered screen. It cannot rule out a flash, so it never influences a state verdict.
