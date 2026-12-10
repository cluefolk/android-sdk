import com.vanniktech.maven.publish.AndroidSingleVariantLibrary

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("com.vanniktech.maven.publish")
}
group = "com.cluefolk"
version = "0.4.1"
android {
    namespace = "com.cluefolk.sdk"
    compileSdk = 34
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        // The SDK reports its version to Cluefolk with each conversation.
        buildConfigField("String", "SDK_VERSION", "\"$version\"")
        // Games compile with what their engine allows; Unity 2022.3 ships AGP 7.4.
        aarMetadata { minCompileSdk = 34 }
    }
    buildFeatures { buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_1_8; targetCompatibility = JavaVersion.VERSION_1_8 }
    // AndroidX versions are pinned on purpose (see dependencies), not stale.
    lint { warningsAsErrors = true; abortOnError = true; disable += "GradleDependency" }
}
// Keep the APK bytecode and Kotlin metadata readable by Unity 2022.3's
// D8, R8 and lint. Java 8 is also the SDK's public JVM target.
tasks.withType<JavaCompile>().configureEach { options.compilerArgs.add("-Xlint:-options") }
kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_1_8)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_1_8)
    }
}
dependencies {
    // Older AndroidX artifacts still request jdk7/jdk8. Publishing the aligned
    // Kotlin 1.8 dependency avoids duplicate classes in older Gradle consumers.
    api("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.22")
    // These AndroidX versions have lint checks compatible with Unity's JDK 11.
    implementation("androidx.activity:activity:1.7.2")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.webkit:webkit:1.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
}

// Released to Maven Central as com.cluefolk:android-sdk. Central requires signed
// artifacts; without a signing key (local builds, publishToMavenLocal) they stay unsigned.
mavenPublishing {
    configure(AndroidSingleVariantLibrary(variant = "release", sourcesJar = true, publishJavadocJar = true))
    coordinates("com.cluefolk", "android-sdk", version.toString())
    publishToMavenCentral()
    if (providers.gradleProperty("signingInMemoryKey").isPresent || providers.gradleProperty("signing.keyId").isPresent) signAllPublications()
    pom {
        name.set("Cluefolk Android SDK")
        description.set("In-game player support for Android games: players chat with your support team from inside the game.")
        inceptionYear.set("2026")
        url.set("https://github.com/cluefolk/android-sdk")
        licenses { license { name.set("MIT License"); url.set("https://opensource.org/license/mit"); distribution.set("repo") } }
        developers { developer { id.set("cluefolk"); name.set("Cluefolk"); url.set("https://cluefolk.com") } }
        scm {
            url.set("https://github.com/cluefolk/android-sdk")
            connection.set("scm:git:https://github.com/cluefolk/android-sdk.git")
            developerConnection.set("scm:git:ssh://git@github.com/cluefolk/android-sdk.git")
        }
    }
}
