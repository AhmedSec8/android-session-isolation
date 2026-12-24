import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-library`
    `maven-publish`
}

group = "com.ahmedsec8.sessionisolation"
version = rootProject.version

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        allWarningsAsErrors = true
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

publishing {
    publications {
        create<MavenPublication>("clientReport") {
            artifactId = "session-isolation-client-report"
            from(components["java"])
        }
    }
}

dependencies {
    api(project(":testkit"))
    implementation(libs.serialization.json)
    testImplementation(libs.junit)
}

/** Writes a report again, in any language, from the record of an earlier run. The app is not run. */
tasks.register<JavaExec>("renderReport") {
    val languageHelp = "Choose the language of the report: -Planguage=ar, -Planguage=en or -Planguage=both"
    group = "client report"
    description = "Writes a client report from an existing results.json: -Precord=<results.json> -Planguage=ar|en|both"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "com.ahmedsec8.sessionisolation.clientreport.RenderKt"
    val record = providers.gradleProperty("record")
    val language = providers.gradleProperty("language")
    val base = rootProject.layout.projectDirectory.asFile
    argumentProviders.add {
        listOf(
            "--record=${base.resolve(record.orNull ?: throw GradleException("Say which run: -Precord=<path to results.json>"))}",
            "--language=${language.orNull ?: throw GradleException(languageHelp)}",
        )
    }
}

/** For a build without access to the code: a report from screen readings alone. */
tasks.register<JavaExec>("screenReport") {
    val languageHelp = "Choose the language of the report: -Planguage=ar, -Planguage=en or -Planguage=both"
    group = "client report"
    description = "Writes a client report from screen readings only: -Preadings=<folder> -PprojectName=<name> -Planguage=ar|en|both"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "com.ahmedsec8.sessionisolation.clientreport.ScreenOnlyKt"
    val readings = providers.gradleProperty("readings")
    val projectName = providers.gradleProperty("projectName")
    val language = providers.gradleProperty("language")
    val base = rootProject.layout.projectDirectory.asFile
    val retestOf = providers.gradleProperty("retestOf")
    val output = rootProject.layout.buildDirectory.dir("client-reports").get().asFile
    argumentProviders.add {
        listOf(
            "--readings=${base.resolve(readings.orNull ?: throw GradleException("Say where the readings are: -Preadings=<folder>"))}",
            "--project=${projectName.orNull?.ifBlank { null } ?: throw GradleException("Name the project: -PprojectName=<name>")}",
            "--language=${language.orNull ?: throw GradleException(languageHelp)}",
            "--retest-of=${retestOf.map { base.resolve(it).path }.getOrElse("")}",
            "--output=$output",
        )
    }
}
