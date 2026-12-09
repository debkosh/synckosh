plugins {
    id("org.jetbrains.kotlin.jvm")
    id("maven-publish")
}

// JitPack builds from a tag or a commit and passes it as -PsynckoshVersion (see jitpack.yml);
// a local build is 0.0.0-local.
val synckoshVersion = (project.findProperty("synckoshVersion") as String?) ?: "0.0.0-local"

kotlin {
    jvmToolchain(17)
    explicitApi()
}

java {
    withSourcesJar()
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // The sync tests build and run the Go test server from the repo root.
    systemProperty("synckosh.repo", rootProject.projectDir.parentFile.absolutePath)
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "com.github.debkosh.synckosh" // JitPack puts a repo with several artifacts under its own group
            artifactId = "synckosh"
            version = synckoshVersion
            from(components["java"])
        }
    }
}
