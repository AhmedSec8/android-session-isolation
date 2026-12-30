# android-session-isolation

[![verify](https://github.com/AhmedSec8/android-session-isolation/actions/workflows/ci.yml/badge.svg)](https://github.com/AhmedSec8/android-session-isolation/actions/workflows/ci.yml) [العربية](README.ar.md)

A Kotlin test kit that answers one question about an Android app: **can an old response overwrite the current user's data after logout?**

User A refreshes on a slow network, signs out, and user B signs in on the same phone. Then A's response arrives. In many apps nothing asks whose response it is.

| Before the fix | After the fix |
|---|---|
| ![User B is signed in, user A's profile is shown](docs/images/demo-vulnerable.png) | ![User B is signed in, user B's profile is shown](docs/images/demo-fixed.png) |

Both pictures come from the UI test of this repository, after the same taps on an Android 14 emulator.

## Try it

**On a phone.** Install `session-demo.apk` from the [latest release](https://github.com/AhmedSec8/android-session-isolation/releases/latest) and follow the four steps on its screen. It works offline, in English and Arabic.

**In a browser.** Two sample reports open directly: [before the fix](https://ahmedsec8.github.io/reports/android-before.html#en), and [after it](https://ahmedsec8.github.io/reports/android-after.html#en).

**On a computer** with Java 17 or newer:

```sh
git clone https://github.com/AhmedSec8/android-session-isolation.git
cd android-session-isolation
./gradlew clientReport
```

This runs the tests on the demo app and prints where the report is. On Windows, type `gradlew` instead of `./gradlew`.

## Use it on your app

**1. Add the kit.** In `settings.gradle.kts`, add JitPack to the repositories:

```kotlin
maven("https://jitpack.io") {
    content { includeGroup("com.github.AhmedSec8.android-session-isolation") }
}
```

and in the module with your ViewModel:

```kotlin
testImplementation("com.github.AhmedSec8.android-session-isolation:session-isolation-client-report:v0.7.0")
```

**2. Connect your ViewModel.** Nothing in the app changes. A small class in the test gives the ViewModel a made-up data source, copies what it shows, and forwards three calls:

```kotlin
class InboxSubject(environment: TestEnvironment<Inbox>) : SessionSubject<Inbox> {
    private val model = InboxViewModel(api = { token -> environment.backend.respond(token) })
    private val shown = environment.stateFlow(Inbox(), Inbox::loading, { it.error != null }) { "${it.user} ${it.message} ${it.error}" }

    init {
        environment.follow(model.viewModelScope)
        environment.scope.launch { model.state.collect { shown.value = it } }
    }

    override fun signIn(login: SyntheticLogin) = model.signIn(login.user, login.token)
    override fun signOut() = model.signOut()
    override fun requestData() = model.refresh()
    override fun exposedState() = model.state.value
}
```

If the app removes the screen at sign-out, make a new ViewModel in `signIn()` and clear the old one in `signOut()`, as the app does: [example](demo-app/src/test/kotlin/com/ahmedsec8/sessiondemo/app/UnchangedViewModelTest.kt).

**3. Test it.**

```kotlin
@Test
fun inboxIsIsolated() = assertSessionIsolated { InboxSubject(it) }
```

It is a local unit test and takes about a second. If something leaks, the message names the situation and shows the state:

```
Session isolation: 3 of 11 scenarios passed, 8 failed.

FAIL AFTER_NEXT_LOAD: After the next user’s data has loaded
  Data or the name of a user who had signed out was in the state while someone else was signed in.
  The state was: user-b [syn:s1:r2] null
```

If your app also changes its session or its state off the main thread, write `assertSessionIsolated(severalThreads = true)`; three more scenarios run then. If the app protects itself by cancelling its requests, and its client drops a cancelled request, as Retrofit and Ktor do, write `delivery = DeliveryMode.HONOURS_CANCELLATION`. If errors go to a snackbar, which this state does not know, write `accepted = setOf(EvidenceGap.ERROR_NOT_OBSERVED)`. The complete example is [`OrdinaryViewModelTest`](demo-app/src/test/kotlin/com/ahmedsec8/sessiondemo/app/OrdinaryViewModelTest.kt).

## On an app by somebody else

[Lissen](https://github.com/GrakovNe/lissen-android) is an open source audiobook player with sign-in and sign-out. Its library screen, unchanged, passes 11 of 11 scenarios. If the app kept that screen when somebody signs out, only 2 would pass. [What was checked and how to repeat it](examples/lissen).

## A report for the client

```kotlin
@Test
fun reportForTheClient() {
    writeClientReport(project = "Shop", version = "1.4.0") { InboxSubject(it) }
}
```

This writes `build/client-reports/<run>/report.html` in your module: one file, with the answer first, that can be sent by itself and printed to A4. E-mail addresses, tokens and passwords in the usual forms are replaced. Look through it all the same before you send it: the tool cannot know every private text. It has Arabic and English, and the reader switches between them at the top. If the client asked for one language, add `language = "ar"` or `language = "en"`.

| English | Arabic |
|---|---|
| ![Client report in English](docs/images/client-report-en.png) | ![Client report in Arabic](docs/images/client-report-ar.png) |

The report keeps two answers apart: what the app held in its memory, and what was really on the screen. After a fix, pass the earlier `results.json` as `retestOf` to show the two runs side by side.

## The defect and the fix

This code clears the state on sign-out and writes atomically. It still leaks:

```kotlin
val profile = api.loadProfile(token)
state.update { it.copy(profile = profile) }
```

The fix gives every sign-in and sign-out a new generation, keeps it *inside* the state, and compares it in the same atomic step as the write:

```kotlin
state.update { current ->
    if (current.generation == asking.generation) current.copy(profile = profile) else current
}
```

Full versions: [`StaleAcceptingSessionStore`](demo-session/src/main/kotlin/com/ahmedsec8/sessiondemo/StaleAcceptingSessionStore.kt) and [`GenerationGuardedSessionStore`](demo-session/src/main/kotlin/com/ahmedsec8/sessiondemo/GenerationGuardedSessionStore.kt).

## Why the verdict can be trusted

- Time is virtual and every response waits at a gate, so there are no sleeps and no lucky timing.
- Every write to the state is recorded, also one that is replaced before a collector could see it.
- The judge reads only that recording. It does not know which implementation produced it, and without enough evidence it says `INCONCLUSIVE`, not `PASS`.
- The kit is tested on fixes that look right and are not, such as comparing user ids or checking the session before the write. The right verdict is known for each of the 425 runs, and one mismatch fails the build.

[docs/METHOD.md](docs/METHOD.md) explains the 14 scenarios, the wrong fixes and where each one leaks.

## Scope

The kit checks one `StateFlow` at a time, through your code. For an app without its source it can judge what the screen showed, see [the screen](docs/METHOD.md#the-screen). Files, databases, notifications and the server's own sessions are outside of it. [What to know before you rely on it](docs/METHOD.md#good-to-know) has the details.

It is about [MASWE-0024: Sensitive Data Accessible After Session Termination](https://mas.owasp.org/MASWE/MASVS-AUTH/MASWE-0024/) and [CWE-488: Exposure of Data Element to Wrong Session](https://cwe.mitre.org/data/definitions/488.html). [SessionBoundary](https://github.com/zeroJoker77/SessionBoundary) looks at the files an app leaves on the device after logout; this project looks at responses still in flight.

## Work on the kit

```sh
./gradlew verify                 # every test, lint and the technical report; needs the Android SDK
./gradlew verify -Pdevice        # also the UI test, on a connected phone or emulator
./gradlew clientReport -Pdevice  # a client report with pictures of the screen
```

| Module | Contents |
|---|---|
| `testkit` | The library: driver, recorder, judge, technical report. No Android dependency. |
| `client-report` | The report for the client, in Arabic and English. |
| `demo-session` | The vulnerable and the fixed version of a profile card and a message list. |
| `evidence` | The predictions, the wrong fixes, and the programs that run them. |
| `demo-app` | A one-screen Compose app and its UI test. It has no internet permission. |

All data is made up and local. [MIT licence](LICENSE). The reports contain the fonts [Noto Naskh Arabic](https://github.com/notofonts/arabic) and [Arimo](https://github.com/googlefonts/arimo) under the [SIL Open Font License](client-report/src/main/resources/client-report/fonts/LICENSE.txt).
