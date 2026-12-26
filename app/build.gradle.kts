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

// Pinned (stable) signing, supplied only via environment — CI decodes the
// ANDROID_KEYSTORE_BASE64 secret to a temp file and exports these; locally
// the owner exports them by hand. Values are never read from the repo and
// never logged (only the NAMES of missing vars are reported).
//
// Graceful fallback: anything short of a complete, usable set (no vars, a
// partial set while secrets are still being added one by one, or a path
// that does not exist) warns and falls back to the ephemeral debug key
// instead of failing the build. A complete set with wrong passwords still
// fails at signing time, on purpose: silently shipping an APK signed with
// a different key would break updates and Google sign-in.
val pinnedEnv = linkedMapOf(
    "ANDROID_KEYSTORE_PATH" to System.getenv("ANDROID_KEYSTORE_PATH")?.trim()?.takeIf { it.isNotEmpty() },
    "ANDROID_KEYSTORE_PASSWORD" to System.getenv("ANDROID_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() },
    "ANDROID_KEY_ALIAS" to System.getenv("ANDROID_KEY_ALIAS")?.trim()?.takeIf { it.isNotEmpty() },
    "ANDROID_KEY_PASSWORD" to System.getenv("ANDROID_KEY_PASSWORD")?.takeIf { it.isNotBlank() },
)
val pinnedKeystorePath = pinnedEnv["ANDROID_KEYSTORE_PATH"]
val missingPinnedVars = pinnedEnv.filterValues { it == null }.keys
val pinnedKeystoreFile = pinnedKeystorePath?.let { file(it) }
val hasPinnedSigning = missingPinnedVars.isEmpty() && pinnedKeystoreFile?.isFile == true
// CI sets ANDROID_REQUIRE_PINNED_SIGNING=true only for the release
// build step of a pinned run (all 4 signing secrets present). In
// that mode the graceful fallback below is disabled: an incomplete
// or unusable pinned env must fail the build, never silently ship
// an ephemeral-signed APK as the production release. Local builds
// and ephemeral CI runs leave it unset/false and keep the fallback.
val requirePinnedSigning = when (
    System.getenv("ANDROID_REQUIRE_PINNED_SIGNING")?.trim()?.lowercase()
) {
    null, "", "false" -> false
    "true" -> true
    else -> error(
        "ANDROID_REQUIRE_PINNED_SIGNING must be 'true' or 'false' " +
            "when set; refusing to guess whether pinned signing " +
            "is required for this build."
    )
}
if (requirePinnedSigning && !hasPinnedSigning) {
    val reason = when {
        missingPinnedVars.isNotEmpty() ->
            "missing: ${missingPinnedVars.joinToString(", ")}"
        else -> "ANDROID_KEYSTORE_PATH does not exist"
    }
    error(
        "ANDROID_REQUIRE_PINNED_SIGNING=true but pinned signing is " +
            "not usable ($reason); refusing to fall back to ephemeral " +
            "debug signing for a pinned release."
    )
}
if (!hasPinnedSigning) {
    val reason = when {
        missingPinnedVars.size == pinnedEnv.size -> "pinned signing not configured"
        missingPinnedVars.isNotEmpty() ->
            "partial pinned-signing env (missing: ${missingPinnedVars.joinToString(", ")})"
        else -> "ANDROID_KEYSTORE_PATH does not exist"
    }
    logger.warn(
        "WARNING: $reason; falling back to ephemeral debug signing, " +
            "SHA-1 changes between CI runs."
    )
}
// CI detects the real format from the file magic (JKS = FE ED FE ED) and
// exports ANDROID_KEYSTORE_TYPE; PKCS12 is the keytool default since JDK 9.
// Note: for PKCS12 the key password must equal the store password or
// signing fails with UnrecoverableKeyException (verified on JDK 21).
val pinnedStoreType = when (
    val raw = System.getenv("ANDROID_KEYSTORE_TYPE")?.trim()?.uppercase()
) {
    null, "" -> "PKCS12"
    "PKCS12", "JKS" -> raw
    else -> error(
        "ANDROID_KEYSTORE_TYPE must be PKCS12 or JKS when set; " +
            "refusing to guess the pinned keystore format."
    )
}
// Release only: debug builds always use the debug key (below), so a
// pinned release certificate can never leak into a debuggable APK.
val chosenSigningConfig = if (hasPinnedSigning) "pinned" else "debug"

// CI passes the run number so every release has a strictly increasing
// versionCode matching its v1.0.<run> tag; local builds stay 1 / 1.0.0.
val ciVersionCode = System.getenv("ANDROID_VERSION_CODE")?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.let { raw ->
        raw.toIntOrNull()?.takeIf { it > 0 } ?: error(
            "ANDROID_VERSION_CODE is set but is not a positive " +
                "integer; refusing to fall back to versionCode 1."
        )
    } ?: 1
val ciVersionName = System.getenv("ANDROID_VERSION_NAME")?.trim()
    ?.takeIf { it.isNotBlank() } ?: "1.0.0"

// Google connector (Gmail/Calendar/Drive/Docs/Sheets) OAuth redirect.
// Google only accepts the reversed client ID as the redirect scheme:
//   com.googleusercontent.apps.<client-id-prefix>:/oauth2redirect/<id>
// (see connectors/Connectors.kt googleRedirectUri). Android can only
// deliver that redirect if the manifest declares an intent-filter for
// the exact scheme, and a manifest cannot read the client ID the user
// pastes into the app at runtime — so the scheme is a build-time
// manifest placeholder derived from the (public, not secret) Android
// OAuth client ID supplied via -PgoogleOAuthClientId=... or the
// GOOGLE_OAUTH_CLIENT_ID environment variable (CI: a repo variable is
// enough; it is not a secret and needs no masking). The client ID
// entered in the app must be this same ID, or Google's redirect scheme
// will not match the manifest and the browser round-trip cannot land.
//
// Unset: a clearly-non-matching placeholder scheme keeps the build
// working (existing websitebuilder://oauth flow unaffected), but the
// Google redirect will not reach the app until rebuilt with the ID.
// Set but malformed: fail the build loudly rather than silently
// shipping an APK whose Google sign-in can never return. The value
// itself is never echoed in logs/errors.
val googleOAuthClientId = (
    (project.findProperty("googleOAuthClientId") as? String)
        ?: System.getenv("GOOGLE_OAUTH_CLIENT_ID")
    )?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
val googleOAuthRedirectScheme: String = googleOAuthClientId?.let { clientId ->
    val suffix = ".apps.googleusercontent.com"
    val prefix = clientId.removeSuffix(suffix)
    // Mirror googleRedirectUri's validation exactly.
    if (!clientId.endsWith(suffix) || prefix.isEmpty() ||
        // The documented placeholder must fail loudly when set
        // explicitly, not build a scheme that can never match
        // (connectors-google L2; unset keeps the warned fallback).
        prefix == "replace-with-client-id-prefix" ||
        !prefix.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    ) {
        error(
            "GOOGLE_OAUTH_CLIENT_ID / -PgoogleOAuthClientId is not a " +
                "well-formed Android OAuth client ID " +
                "(expected <prefix>.apps.googleusercontent.com). " +
                "In CI this comes from repo Settings -> Secrets and " +
                "variables -> Actions -> Variables " +
                "(GOOGLE_OAUTH_CLIENT_ID); fix it there and re-run. " +
                "Refusing to build an APK whose Google OAuth redirect " +
                "can never be delivered."
        )
    }
    "com.googleusercontent.apps.$prefix"
} ?: run {
    logger.warn(
        "WARNING: GOOGLE_OAUTH_CLIENT_ID not set; Google connector " +
            "redirect scheme uses a placeholder, so the Google OAuth " +
            "browser redirect will not reach the app in this build."
    )
    "com.googleusercontent.apps.replace-with-client-id-prefix"
}

// Pinned CI release (see requirePinnedSigning above): Firebase and
// Google OAuth config are mandatory, not graceful-degradation
// options. A missing/wrong-package google-services.json or an unset
// client ID must fail here rather than ship a degraded production
// APK. Local/ephemeral builds keep the fallbacks above. Only
// presence/package are checked; no config values are logged.
if (requirePinnedSigning) {
    if (!hasGoogleServices) {
        error(
            "ANDROID_REQUIRE_PINNED_SIGNING=true but " +
                "app/google-services.json is missing; refusing to " +
                "build a pinned release with Firebase inert."
        )
    }
    if (!file("google-services.json").readText()
            .contains("com.farid.websitebuilder")
    ) {
        error(
            "app/google-services.json does not mention package " +
                "com.farid.websitebuilder; refusing to build a " +
                "pinned release with mismatched Firebase config."
        )
    }
    if (googleOAuthClientId == null) {
        error(
            "ANDROID_REQUIRE_PINNED_SIGNING=true but " +
                "GOOGLE_OAUTH_CLIENT_ID is not set. In CI, set repo " +
                "variable GOOGLE_OAUTH_CLIENT_ID (Settings -> Secrets " +
                "and variables -> Actions -> Variables) to the Android " +
                "OAuth client ID, then re-run; this is a configuration " +
                "gate, not a code failure. Refusing to build a pinned " +
                "release whose Google OAuth redirect can never be " +
                "delivered."
        )
    }
}

android {
    namespace = "com.farid.websitebuilder"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.farid.websitebuilder"
        minSdk = 26
        targetSdk = 34
        versionCode = ciVersionCode
        versionName = ciVersionName
        // Bengali-first UI (default values/ strings are Bengali); library
        // strings are only needed in English/Bengali. Strips every other
        // AppCompat/Material/Play-services translation from resources.arsc.
        resourceConfigurations += listOf("en", "bn")
        // Reversed-client-ID scheme for the Google connector OAuth
        // redirect intent-filter in AndroidManifest.xml (derived
        // above; placeholder default when no client ID is supplied).
        manifestPlaceholders["googleOAuthRedirectScheme"] =
            googleOAuthRedirectScheme
        // S9: the same (public, not secret) client ID as a
        // runtime default, so the user does not have to paste
        // into the app the exact ID the build already used for
        // the redirect scheme. A pasted ID in the app still
        // overrides it (ConnectorConfig); empty when unset, in
        // which case the paste path is the only one, as before.
        // googleOAuthClientId is validated above to
        // [a-z0-9.-] + the fixed suffix, so quoting is safe.
        // AdMob IDs (public, not secret). All-or-none: either all
        // three env IDs are set and well-formed for publisher
        // pub-9495063386887262, or the owner's real AdMob ids below
        // are used.
        // Partial/malformed fails the build instead of silently
        // mixing real + test ids (no-fill nobody would notice).
        val admobEnv = listOf("ADMOB_APP_ID", "ADMOB_BANNER_UNIT_ID",
            "ADMOB_INTERSTITIAL_UNIT_ID")
            .map { System.getenv(it)?.trim()?.takeIf { v -> v.isNotEmpty() } }
        val admobIds = when {
            admobEnv.all { it == null } -> listOf(
                "ca-app-pub-9495063386887262~1046628286",
                "ca-app-pub-9495063386887262/4542874375",
                "ca-app-pub-9495063386887262/5420987568")
            admobEnv.all { it != null } -> {
                val (appId, bannerId, interstitialId) =
                    admobEnv.filterNotNull()
                val pub = "ca-app-pub-9495063386887262"
                require(appId.startsWith("$pub~") &&
                    bannerId.startsWith("$pub/") &&
                    interstitialId.startsWith("$pub/")) {
                    "ADMOB_* ids must belong to publisher " +
                        "pub-9495063386887262 (app id with ~, units with /)"
                }
                admobEnv.filterNotNull()
            }
            else -> error(
                "ADMOB_APP_ID, ADMOB_BANNER_UNIT_ID and " +
                    "ADMOB_INTERSTITIAL_UNIT_ID must be set together " +
                    "or not at all")
        }
        manifestPlaceholders["admobAppId"] = admobIds[0]
        buildConfigField("String", "ADMOB_BANNER_UNIT_ID",
            "\"" + admobIds[1] + "\"")
        buildConfigField("String", "ADMOB_INTERSTITIAL_UNIT_ID",
            "\"" + admobIds[2] + "\"")
        buildConfigField(
            "String",
            "GOOGLE_OAUTH_CLIENT_ID",
            "\"" + (googleOAuthClientId ?: "") + "\"",
        )
    }

    signingConfigs {
        create("debugConfig") {
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (hasPinnedSigning) {
            create("pinned") {
                storeFile = file(pinnedKeystorePath!!)
                storePassword = pinnedEnv["ANDROID_KEYSTORE_PASSWORD"]
                keyAlias = pinnedEnv["ANDROID_KEY_ALIAS"]
                keyPassword = pinnedEnv["ANDROID_KEY_PASSWORD"]
                storeType = pinnedStoreType
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debugConfig")
            // Google test ad IDs in debug: never serve/click real ads
            // while testing. Release keeps the owner's real IDs.
            manifestPlaceholders["admobAppId"] =
                "ca-app-pub-3940256099942544~3347511713"
            buildConfigField("String", "ADMOB_BANNER_UNIT_ID",
                "\"ca-app-pub-3940256099942544/6300978111\"")
            buildConfigField("String", "ADMOB_INTERSTITIAL_UNIT_ID",
                "\"ca-app-pub-3940256099942544/1033173712\"")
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
            // Pinned key when the full env set is present, ephemeral
            // debug key otherwise (see chosenSigningConfig above).
            // Debug builds never use the pinned key.
            signingConfig = signingConfigs.getByName(chosenSigningConfig)
        }
    }

    lint {
        // Lint the shipped code, not unit/androidTest sources:
        // lintAnalyzeReleaseUnitTest stalled CI for minutes and
        // blocked nothing useful (tests already run as their own
        // jobs). Keeps lintRelease fast and non-blocking.
        checkTestSources = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        viewBinding = true
        // S9: GOOGLE_OAUTH_CLIENT_ID as a runtime default.
        buildConfig = true
    }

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
    // Multi-profile WebView isolation (ProfileStore + WebViewCompat.setProfile)
    // for provider-wise multi-account sessions. Uses the cached 1.11.0-alpha02
    // artifact compatible with compileSdk 34.
    implementation("androidx.webkit:webkit:1.11.0-alpha02")
    // lifecycle-service removed: no LifecycleService usage anywhere.
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    // S9: Custom Tabs for the OAuth sign-in launch only
    // (ConnectorsUi ConnectorOAuth.launch). Browsers without a
    // Custom Tabs provider fall back to a plain ACTION_VIEW by
    // the library itself; the redirect handling is unchanged.
    implementation("androidx.browser:browser:1.7.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Firebase (same project as the website: Auth + Firestore key pools).
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-auth-ktx")
    implementation("com.google.firebase:firebase-firestore-ktx")
    implementation("com.google.firebase:firebase-messaging-ktx")
    implementation("com.google.android.gms:play-services-auth:21.2.0")
    // AdMob (banner + interstitial + UMP consent). 23.x is the last
    // line compatible with compileSdk 34.
    implementation("com.google.android.gms:play-services-ads:23.6.0")
    implementation("com.google.android.ump:user-messaging-platform:3.0.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
