plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    // Applied only when google-services.json is present (Firebase project config,
    // supplied by the owner; the app also runs without it in local mode).
    id("com.google.gms.google-services") apply false
}

val hasGoogleServices = file("google-services.json").exists()
if (hasGoogleServices) {
    apply(plugin = "com.google.gms.google-services")
}

val pinnedKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val pinnedStorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
val pinnedKeyAlias = System.getenv("ANDROID_KEY_ALIAS")?.takeIf { it.isNotBlank() }
val pinnedKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
val pinnedValues = listOf(pinnedKeystorePath, pinnedStorePassword, pinnedKeyAlias, pinnedKeyPassword)
val hasPinnedSigning = pinnedValues.all { it != null }
require(hasPinnedSigning || pinnedValues.all { it == null }) {
    "Partial pinned-signing env: set all of ANDROID_KEYSTORE_PATH, " +
        "ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS, ANDROID_KEY_PASSWORD, or none."
}
if (hasPinnedSigning) {
    require(file(pinnedKeystorePath!!).isFile) { "ANDROID_KEYSTORE_PATH does not exist" }
} else {
    logger.warn("WARNING: pinned signing not configured; ephemeral debug signing, SHA-1 changes between CI runs.")
}
val chosenSigningConfig = if (hasPinnedSigning) "pinned" else "debug"

android {
    namespace = "com.farid.websitebuilder"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.farid.websitebuilder"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
        // Bengali-first UI (default values/ strings are Bengali); library
        // strings are only needed in English/Bengali. Strips every other
        // AppCompat/Material/Play-services translation from resources.arsc.
        resourceConfigurations += listOf("en", "bn")
    }

    signingConfigs {
        if (hasPinnedSigning) {
            create("pinned") {
                storeFile = file(pinnedKeystorePath!!)
                storePassword = pinnedStorePassword
                keyAlias = pinnedKeyAlias
                keyPassword = pinnedKeyPassword
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName(chosenSigningConfig)
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // Release APK targets the owner's Galaxy A07 (arm64-v8a). This
            // drops the armeabi-v7a/x86/x86_64 copies of native libs pulled
            // in transitively (Conscrypt via Firestore's gRPC), which are
            // stored uncompressed in the APK. Debug builds stay universal,
            // so emulators still work; delete this block for a universal
            // release APK.
            ndk {
                abiFilters += "arm64-v8a"
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Signed with the debug key so CI can release an installable APK
            // with no secrets in the repo. Owner can swap in a release keystore later.
            signingConfig = signingConfigs.getByName(chosenSigningConfig)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true }

    packaging {
        resources {
            // Build-time/debug metadata only; nothing at runtime reads these
            // (no kotlin-reflect in the app, so .kotlin_module is unused).
            excludes += setOf(
                "/META-INF/*.version",
                "/META-INF/*.kotlin_module",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.fragment:fragment-ktx:1.8.2")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    // lifecycle-service and androidx.webkit removed: no LifecycleService and
    // no androidx.webkit usage anywhere (WebView/CookieManager are framework
    // android.webkit). R8 stripped them from release anyway; this also
    // shrinks debug APKs and the dependency graph.
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Firebase (same project as the website: Auth + Firestore key pools).
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-auth-ktx")
    implementation("com.google.firebase:firebase-firestore-ktx")
    implementation("com.google.firebase:firebase-messaging-ktx")
    implementation("com.google.android.gms:play-services-auth:21.2.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
