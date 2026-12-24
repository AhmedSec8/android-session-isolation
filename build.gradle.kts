plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

version = "0.2.0"

tasks.register("verify") {
    group = "verification"
    description = "Runs every test and check, then writes the report. Add -Pdevice to include the UI test on a connected device."
    dependsOn(":testkit:check", ":demo-session:check", ":evidence:check", ":client-report:check", ":demo-app:lintDebug", ":evidence:report")
}
