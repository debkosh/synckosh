plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
}

val synckoshVersion = (project.findProperty("synckoshVersion") as String?) ?: "0.0.0-local"

android {
    namespace = "com.debkosh.synckosh.android"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

kotlin {
    explicitApi()
}

dependencies {
    // Platform APIs only at runtime, and the core, published as com.github.debkosh.synckosh:synckosh.
    api(project(":core"))
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "com.github.debkosh.synckosh"
            artifactId = "synckosh-android"
            version = synckoshVersion
            afterEvaluate { from(components["release"]) }
        }
    }
}
