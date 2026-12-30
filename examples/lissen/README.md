# The kit on an app by somebody else

[العربية](README.ar.md)

[Lissen](https://github.com/GrakovNe/lissen-android) is an open source Android player for [Audiobookshelf](https://www.audiobookshelf.org) servers. It was written without this kit in mind, and nothing in it was changed for the test.

The question: two people use the same phone. Can the first one’s listening list, asked for just before signing out, appear on the second one’s library screen?

## Results

Lissen 1.14.4, commit [`2d317af`](https://github.com/GrakovNe/lissen-android/tree/2d317afb44db73ce1f61e8c5ddc60dd7f0e3c2f9), its own `LibraryViewModel`:

| | Scenarios passed |
|---|---|
| Lissen as it is | **11 of 11** |
| The same screen, if it were kept when somebody signs out | 2 of 11 |

Lissen’s ViewModel never asks whose answer it gets. It is safe all the same, because leaving for the sign-in screen removes the library screen, and its ViewModel with it. The second line shows that this is what protects it, and that the kit notices if it goes missing, for example after a change of the navigation.

This is about one screen of the app and what it keeps in memory. The player, the files on the phone and the server were not checked.

## Do it yourself

With Java 25 and the Android SDK:

```sh
git clone https://github.com/AhmedSec8/android-session-isolation.git
git clone https://github.com/GrakovNe/lissen-android.git
cd lissen-android
git checkout 2d317afb44db73ce1f61e8c5ddc60dd7f0e3c2f9
mkdir -p app/src/test/kotlin/org/grakovne/lissen/isolation
cp ../android-session-isolation/examples/lissen/test/*.kt app/src/test/kotlin/org/grakovne/lissen/isolation/
./gradlew --init-script ../android-session-isolation/examples/lissen/kit.init.gradle.kts :app:testDebugUnitTest --tests '*LibraryIsolationTest'
```

[`kit.init.gradle.kts`](kit.init.gradle.kts) adds the kit to Lissen’s tests from outside. In an app of your own, write the two lines from the [README](../../README.md#use-it-on-your-app) into the build files instead.

[`LibraryIsolationTest.kt`](test/LibraryIsolationTest.kt) is all that had to be written. Only the server is made up, in the same way as in Lissen’s own tests.
