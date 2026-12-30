// Adds the test kit to Lissen’s tests, without a change in Lissen’s own build. README.md says how to use it.
val released = "com.github.AhmedSec8.android-session-isolation:session-isolation-client-report:v0.7.0"
val local: String? = System.getProperty("isolation.repository") // for a kit that has not been released yet

settingsEvaluated {
    dependencyResolutionManagement.repositories {
        if (local == null) maven("https://jitpack.io") { content { includeGroup("com.github.AhmedSec8.android-session-isolation") } }
        else maven(uri(local)) { content { includeGroup("com.ahmedsec8.sessionisolation") } }
    }
}

gradle.beforeProject {
    if (path == ":app") pluginManager.withPlugin("com.android.application") {
        dependencies.add("testImplementation", if (local == null) released else "com.ahmedsec8.sessionisolation:session-isolation-client-report:0.7.0")
    }
}
