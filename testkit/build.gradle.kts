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
    explicitApi()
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
