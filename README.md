# android-session-isolation

[![verify](https://github.com/AhmedSec8/android-session-isolation/actions/workflows/ci.yml/badge.svg)](https://github.com/AhmedSec8/android-session-isolation/actions/workflows/ci.yml)

A Kotlin test kit that answers one question about an Android app: **can an old response overwrite the current user's data after logout?**

User A refreshes on a slow network, signs out, and user B signs in on the same phone. Then A's response arrives. In many apps nothing asks whose response it is.

| Before the fix | After the fix |
|---|---|
| ![User B is signed in, user A's profile is shown](docs/images/demo-vulnerable.png) | ![User B is signed in, user B's profile is shown](docs/images/demo-fixed.png) |

Both pictures were taken by the UI test of this repository on an Android 11 emulator, after the same taps.

## The defect and the fix

This code clears the state on sign-out and writes atomically. It still leaks:

```kotlin
val profile = api.loadProfile(token)
state.update { it.copy(profile = profile) }
```

In short, the fix gives every sign-in and sign-out a new generation, keeps it *inside* the state, and compares it in the same atomic step as the write:

```kotlin
state.update { current ->
    if (current.generation == asking.generation) current.copy(profile = profile) else current
}
```

Full versions: [`StaleAcceptingSessionStore`](demo-session/src/main/kotlin/com/ahmedsec8/sessiondemo/StaleAcceptingSessionStore.kt) and [`GenerationGuardedSessionStore`](demo-session/src/main/kotlin/com/ahmedsec8/sessiondemo/GenerationGuardedSessionStore.kt).

## Run it

With only a JDK, version 17 or newer:

```sh
git clone https://github.com/AhmedSec8/android-session-isolation.git
cd android-session-isolation
./gradlew :evidence:run     # every state check, and the technical report
```

With the Android SDK as well:

```sh
./gradlew verify            # every test, lint, and the technical report
./gradlew verify -Pdevice   # the same, plus the UI test on a connected device or emulator
```

Set `ANDROID_HOME` to the SDK, or open the project once in Android Studio. If its licences have been accepted, Gradle downloads what is missing. On Windows, use `gradlew.bat`.

The technical report is written to `build/session-isolation/report.html`, with the same data in `report.json`. The build fails if any verdict differs from the one predicted for it in [`Matrix.kt`](evidence/src/main/kotlin/com/ahmedsec8/sessionisolation/evidence/Matrix.kt).

![Timeline from the report: the state holds session 1's data while session 2 is active](docs/images/report-timeline.png)

## How a verdict is reached

A driver plays the session switch with virtual time and explicit gates, so there are no sleeps and no lucky timing. It issues its own session numbers, and the fake backend answers with a marker tied to the token it was given. A recorder logs **every write** to the state, because a `StateFlow` collector can miss a value that is replaced quickly. A judge then reads the log. It never learns which implementation produced it.

| Observed evidence | Verdict |
|---|---|
| Data, an error or the name of a user whose session is not active appears in the state, even for one write | `FAIL` |
| The state changes in any other way at the very moment an old response arrives | `FAIL` |
| A valid current answer provably reached the app and was not shown, or an error or a spinner stayed after it was over | `FAIL` |
| Everything the scenario has to show was recorded, and none of the above happened | `PASS` |
| Anything needed for a `PASS` is missing, and no violation was seen | `INCONCLUSIVE` |

## Would it notice a bad fix?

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

[`RealHttpTest`](evidence/src/test/kotlin/com/ahmedsec8/sessionisolation/evidence/RealHttpTest.kt) repeats the main case with OkHttp, a loopback server and real threads, to show that the defect is not an artefact of the simulation.

## Use it on your own app

The kit is not on Maven Central. Run `./gradlew publishToMavenLocal`, add `mavenLocal()` to your repositories and this to your module:

```kotlin
testImplementation("com.ahmedsec8.sessionisolation:session-isolation-client-report:0.4.0") // brings the kit with it
testImplementation("junit:junit:4.13.2")
```

Your project needs Kotlin 2.3 or newer. The Android Gradle plugin 9 brings an older one unless you say otherwise in the root `build.gradle.kts`:

```kotlin
buildscript { dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.3.0") } }
```

Your state holder must accept its `MutableStateFlow`, its `CoroutineScope` and its data source from outside. If it takes a dispatcher for background work, give it `environment.backgroundDispatcher`. Then write a small adapter that only forwards calls:

```kotlin
class InboxSubject(environment: TestEnvironment<Inbox>) : SessionSubject<Inbox> {
    private val model = InboxViewModel(
        fetchMessage = environment.backend::respond,
        inbox = environment.stateFlow(Inbox(), Inbox::loading, { it.error != null }) { "${it.user} ${it.message} ${it.error}" },
        scope = environment.scope,
    )

    override fun signIn(login: SyntheticLogin) = model.signIn(login.user, login.token)
    override fun signOut() = model.signOut()
    override fun requestData() = model.refresh()
    override fun exposedState() = model.state.value
}

@Test
fun inboxIsIsolated() {
    for (scenario in Scenario.entries.filter { !it.needsTwoThreads }) {
        for (attempt in 1..scenario.attempts) {
            val judgement = Judge.judge(SessionIsolationCheck { InboxSubject(it) }.run(scenario, attempt = attempt))
            assertEquals("$scenario: ${judgement.violations.ifEmpty { judgement.gaps }}", Verdict.PASS, judgement.verdict)
        }
    }
}
```

Run all 14 scenarios if any session change or state write can happen off the main thread. If none can, run only those with `needsTwoThreads = false`, as above: the others would report a problem the app cannot have.

A complete, tested version is in [`ViewModelIsolationTest`](demo-app/src/test/kotlin/com/ahmedsec8/sessiondemo/app/ViewModelIsolationTest.kt). It runs as a local JVM test, not on a device. [`MessageListSubject`](evidence/src/main/kotlin/com/ahmedsec8/sessionisolation/evidence/MessageListSubject.kt) wires the same judge to a list of messages, where an old entry can hide below correct ones.

## A report for the client, in the client's language

From a test in your project, for your app:

```kotlin
@Test
fun reportForTheClient() {
    writeClientReport(
        project = "Shop", version = "1.4.0",
        language = "ar", // what the client asked for: ar, en or both
        output = Path("build/client-reports"),
        severalThreads = false,
    ) { InboxSubject(it) } // from com.ahmedsec8.sessionisolation.clientreport
}
```

This test stays green even if the report says that the app failed. The verdicts belong in a test like the one above.

To see one first, run it on the demo app of this repository:

```sh
./gradlew clientReport -Planguage=ar            # or en, or both; needs only a JDK
./gradlew clientReport -Planguage=both -Pdevice # adds what the screen showed, with pictures
```

| `-Planguage=en` | `-Planguage=ar` |
|---|---|
| ![Client report in English](docs/images/client-report-en.png) | ![Client report in Arabic](docs/images/client-report-ar.png) |

Both pictures show the top of a report on the demo build with the deliberate defect.

The client chooses the language. Without a choice nothing runs; the kit never looks at the computer, the browser or the tested app for an answer. Each run gets its own folder with `results.json`, the attachments and one page per chosen language. The pages work offline and print to A4.

- **One record, any language.** `./gradlew renderReport -Precord=<results.json> -Planguage=en` writes another language later without running the app again.
- **Checked twice.** Before a page is written, every attached recording is judged again; a verdict that its own recording contradicts is refused. Afterwards the page is read back and compared with the record: results, sessions, values, counts, evidence, the four verdict words, and whether the first sentence says yes, no or neither. A missing translation or a mismatch stops the report, and the results are kept. Whether the sentences are good is not something a program can check.
- **The worst result comes first.** A leak found outside the planned cases still turns the answer at the top into a failure.
- **State and screen are separate answers.** A value in memory is never reported as seen on the screen.
- **Retests.** `-PretestOf=<results.json>`, or `retestOf` in the call, compares case by case with an earlier run of the same project made under the same rules. To try it, make the first run with `-Psubject=vulnerable`, the broken demo build.
- **No source code?** `./gradlew screenReport -Preadings=<folder> -PprojectName=<name> -Planguage=ar` makes a report from screen readings alone. The state layer is then reported as not run. [docs/METHOD.md](docs/METHOD.md#the-screen) shows a readings file that you can write by hand; [`ScreenEvidence`](demo-app/src/sharedTest/kotlin/com/ahmedsec8/sessiondemo/app/ScreenEvidence.kt) writes them from a UI test.

Paths on the command line are relative to the project folder. The planned cases A01 to A08 are defined in [docs/METHOD.md](docs/METHOD.md).

## What it does not tell you

- The state checks are white-box tests. For an app without its source, only the screen can be judged, as described above.
- It covers one `StateFlow` per run. Databases, files, WebViews, notifications and the server's own session handling are not covered.
- It recognises complete markers and user names in the text your adapter renders. A shortened preview or an unread count derived from old data is noticed in the one-thread scenarios, because the text changes while nothing else happens. In the three two-thread scenarios it is not. A field left out is never noticed.
- A text that changes by itself, such as a clock, makes the one-thread scenarios `INCONCLUSIVE` at best. Leave it out of what the adapter renders.
- "Switch during the write" interrupts the first write that carries an old answer. If the app writes several, for example from parallel requests, the later ones are not raced.
- Coroutines started at launch or at sign-in are trusted to be collectors. If one of them acts on old data after more than 30 seconds of virtual time, it goes unnoticed. The limit is a parameter. Lower it, for example to `SessionIsolationCheck(settleBudget = 2.seconds) { … }`, if your app puts its own time limit on requests: a request that timed out before the old response came proves nothing and is reported that way.
- Work on a real dispatcher such as `Dispatchers.IO` gets up to a second of real time at each step. If it takes longer, or if a collector that never ends uses one, for example through `flowOn(Dispatchers.Default)`, the scenario ends `INCONCLUSIVE`. An injected `backgroundDispatcher` is exact; on a real one, background work that is over in microseconds can be missed.
- An app whose only protection is to cancel its requests at sign-out fails, because by default the fake backend answers cancelled requests too, as callback bridges do. If your client really drops them, run with `DeliveryMode.HONOURS_CANCELLATION`. What never arrived cannot be tested, so most scenarios then end `INCONCLUSIVE`, even if the app is correct.
- Some correct designs cannot reach `PASS`: requests made from a polling loop or a long-lived collector. An app that shows errors somewhere else, for example in a snackbar, or has no loading indicator, ends `INCONCLUSIVE` in `SINGLE_SESSION`. Timers that start with a user action, such as an automatic sign-out, have to be switched off for the test. Two-thread scenarios also stay `INCONCLUSIVE` if sign-out finishes asynchronously or sign-in starts a collector.
- An app that blocks the calling thread forever will block the test. Set a JUnit timeout.
- A `PASS` covers the interleavings that ran, not every possible one.

[docs/METHOD.md](docs/METHOD.md) has the details, including what each piece of evidence rules out.

## Where this fits

The defect is an instance of [MASWE-0024: Sensitive Data Accessible After Session Termination](https://mas.owasp.org/MASWE/MASVS-AUTH/MASWE-0024/) and [CWE-488: Exposure of Data Element to Wrong Session](https://cwe.mitre.org/data/definitions/488.html). [SessionBoundary](https://github.com/zeroJoker77/SessionBoundary) looks at the same MASWE entry from the other side: files left on the device after logout. This project looks at responses still in flight.

## Modules

| Module | Contents |
|---|---|
| `testkit` | The reusable library: driver, recorder, judge, report. No Android dependency. |
| `demo-session` | The vulnerable and the fixed version of two state holders: a profile card and a message list. |
| `evidence` | The predictions, the deliberately bad fixes, and the programs that run them. |
| `client-report` | The record of a run, both dictionaries, the page and the check that reads it back. |
| `demo-app` | A one-screen Compose app and its UI test. It has no internet permission. |

All data is synthetic and local. [MIT licence](LICENSE).
