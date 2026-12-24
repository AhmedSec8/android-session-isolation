import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-library`
    `maven-publish`
}

group = "com.ahmedsec8.sessionisolation"
version = rootProject.version

kotlin {
    // Built so that projects on Kotlin 2.2 can use it, which is what the Android Gradle plugin 9 brings.
    coreLibrariesVersion = "2.2.20"
    explicitApi()
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        languageVersion = KotlinVersion.KOTLIN_2_2
        apiVersion = KotlinVersion.KOTLIN_2_2
        allWarningsAsErrors = true
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

dependencies {
    api(libs.coroutines.core)
    implementation(libs.coroutines.test)
    api(libs.serialization.json)
    testImplementation(libs.junit)
}

publishing {
    publications {
        create<MavenPublication>("testkit") {
            artifactId = "session-isolation-testkit"
            from(components["java"])
        }
    }
}
