import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        allWarningsAsErrors = true
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

application {
    mainClass = "com.ahmedsec8.sessionisolation.evidence.MainKt"
}

dependencies {
    implementation(project(":testkit"))
    implementation(project(":demo-session"))
    implementation(project(":client-report"))

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp)
    testImplementation(libs.okhttp.mockwebserver)
}

// So that the report lands in the same folder as with the other commands.
tasks.named<JavaExec>("run") { workingDir = rootProject.projectDir }

val onDevice = providers.gradleProperty("device").isPresent

/** Runs the matrix and writes the reports. UI results come from test tasks this one depends on, so they match the current sources. */
val report = tasks.register<JavaExec>("report") {
    group = "verification"
    description = "Runs every isolation check and writes build/session-isolation/report.html and report.json."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = application.mainClass

    val root = rootProject.layout
    args(
        "--project=${root.projectDirectory}",
        "--output=${root.buildDirectory.dir("session-isolation").get()}",
        "--robolectric-results=${root.projectDirectory.dir("demo-app/build/test-results/testDebugUnitTest")}",
    )
    dependsOn(":demo-app:testDebugUnitTest")
    if (onDevice) {
        args("--device-results=${root.projectDirectory.dir("demo-app/build/outputs/androidTest-results/connected/debug")}")
        dependsOn(":demo-app:connectedDebugAndroidTest")
    }
    outputs.upToDateWhen { false }
}

/** A report on the demo app. Without -Planguage it has both languages, and the reader chooses. */
tasks.register<JavaExec>("clientReport") {
    group = "client report"
    description = "Runs the main tests and writes a client report: [-Planguage=ar|en] [-Pdevice] [-Psubject=vulnerable] [-PretestOf=<results.json>]"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "com.ahmedsec8.sessionisolation.evidence.ClientRunKt"

    val root = rootProject.layout
    val language = providers.gradleProperty("language")
    val subject = providers.gradleProperty("subject")
    val retestOf = providers.gradleProperty("retestOf")
    val screenEvidence = root.projectDirectory.dir("demo-app/build/outputs/connected_android_test_additional_output/debugAndroidTest/connected")
    val base = root.projectDirectory.asFile
    val output = root.buildDirectory.dir("client-reports").get().asFile
    val projectVersion = rootProject.version.toString()
    if (onDevice) dependsOn(":demo-app:connectedDebugAndroidTest")
    val screen = if (onDevice) screenEvidence.asFile.path else ""
    argumentProviders.add {
        listOf(
            "--language=${language.getOrElse("")}",
            "--subject=${subject.getOrElse("")}",
            "--retest-of=${retestOf.map { base.resolve(it).path }.getOrElse("")}",
            "--screen=$screen",
            "--project=$base",
            "--version=$projectVersion",
            "--output=$output",
        )
    }
}
