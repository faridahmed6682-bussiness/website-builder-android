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
// Built-in clients: Firebase already registered one Android OAuth
// client per signing SHA-1 for this package, and google-services.json
// (already in the repo) lists them as oauth_client client_type 1
// with package_name + certificate_hash. Deriving the built-in
// client ids from that file means Gmail/Calendar/Drive connect
// with NO manual Client ID entry and NO CI repo variable — the
// previous env-only default shipped "Configuration needed" cards
// whenever vars.GOOGLE_OAUTH_CLIENT_ID was unset. An explicit
// GOOGLE_OAUTH_CLIENT_ID / -PgoogleOAuthClientId still overrides
// (single candidate, no cert hash). Client ids and cert hashes are
// public identifiers, not secrets; values are never logged.
val googleServicesAndroidClients: List<Pair<String, String>> =
    if (hasGoogleServices) {
        val text = file("google-services.json").readText()
        Regex(
            "\"client_id\"\\s*:\\s*\"([a-z0-9-]+\\.apps\\.googleusercontent\\.com)\"" +
                "\\s*,\\s*\"client_type\"\\s*:\\s*1\\b" +
                "[\\s\\S]*?\"package_name\"\\s*:\\s*\"com\\.farid\\.websitebuilder\"" +
                "\\s*,\\s*\"certificate_hash\"\\s*:\\s*\"([0-9a-fA-F]{40})\"",
        ).findAll(text)
            .map { it.groupValues[1].lowercase() to it.groupValues[2].lowercase() }
            .distinctBy { it.first }
            .take(2)
            .toList()
    } else {
        emptyList()
    }
// Effective built-in candidates (id to cert SHA-1): explicit
// override first, else the Firebase-registered Android clients.
val googleOAuthCandidates: List<Pair<String, String>> =
    googleOAuthClientId?.let { listOf(it to "") }
        ?: googleServicesAndroidClients
fun googleRedirectSchemeFor(clientId: String): String {
    val suffix = ".apps.googleusercontent.com"
    val prefix = clientId.removeSuffix(suffix)
    if (!clientId.endsWith(suffix) || prefix.isEmpty() ||
        prefix == "replace-with-client-id-prefix" ||
        !prefix.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    ) {
        error(
            "Built-in Google OAuth client ID is not well-formed " +
                "(expected <prefix>.apps.googleusercontent.com); " +
                "check GOOGLE_OAUTH_CLIENT_ID / app/google-services.json. " +
                "Refusing to build an APK whose Google OAuth redirect " +
                "can never be delivered."
        )
    }
    return "com.googleusercontent.apps.$prefix"
}
val googleOAuthRedirectScheme2: String =
    googleOAuthCandidates.getOrNull(1)?.let {
        googleRedirectSchemeFor(it.first)
    } ?: googleOAuthCandidates.firstOrNull()?.let {
        googleRedirectSchemeFor(it.first)
    } ?: "com.googleusercontent.apps.replace-with-client-id-prefix"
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
} ?: googleServicesAndroidClients.firstOrNull()?.let {
    googleRedirectSchemeFor(it.first)
} ?: run {
    logger.warn(
        "WARNING: no GOOGLE_OAUTH_CLIENT_ID and no Android oauth_client " +
            "in app/google-services.json; Google connector redirect " +
            "scheme uses a placeholder, so the Google OAuth browser " +
            "redirect will not reach the app in this build."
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
    if (googleOAuthCandidates.isEmpty()) {
        error(
            "ANDROID_REQUIRE_PINNED_SIGNING=true but no built-in Google " +
                "OAuth client is available: GOOGLE_OAUTH_CLIENT_ID is " +
                "unset and app/google-services.json has no Android " +
                "oauth_client (client_type 1) for com.farid.websitebuilder. " +
                "Add the pinned signing SHA-1 in Firebase (which creates " +
                "the Android client), refresh google-services.json, or " +
                "set repo variable GOOGLE_OAUTH_CLIENT_ID. Refusing to " +
                "build a pinned release whose Google connector sign-in " +
                "cannot return to the app."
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
        // Second Firebase-registered Android client (older signing
        // key): its scheme is declared too, and the runtime picks
        // the candidate matching this APK's signing SHA-1.
        manifestPlaceholders["googleOAuthRedirectScheme2"] =
            googleOAuthRedirectScheme2
        // Built-in candidates as runtime defaults (id + registered
        // cert SHA-1 each), so the user never pastes a Client ID:
        // ConnectorConfig selects by this APK's signing SHA-1.
        // A pasted ID in the app still overrides (recovery path).
        // Candidate values are regex/validation-constrained to
        // [a-z0-9.-] / hex above, so quoting is safe.
        buildConfigField(
            "String",
            "GOOGLE_OAUTH_CLIENT_ID",
            "\"" + (googleOAuthCandidates.getOrNull(0)?.first ?: "") + "\"",
        )
        buildConfigField(
            "String",
            "GOOGLE_OAUTH_CERT_SHA1",
            "\"" + (googleOAuthCandidates.getOrNull(0)?.second ?: "") + "\"",
        )
        buildConfigField(
            "String",
            "GOOGLE_OAUTH_CLIENT_ID_2",
            "\"" + (googleOAuthCandidates.getOrNull(1)?.first ?: "") + "\"",
        )
        buildConfigField(
            "String",
            "GOOGLE_OAUTH_CERT_SHA1_2",
            "\"" + (googleOAuthCandidates.getOrNull(1)?.second ?: "") + "\"",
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
            // Use the repo's debug keystore for consistent AI Studio builds.
            signingConfig = signingConfigs.getByName("debugConfig")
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
    // lifecycle-service and androidx.webkit removed: no LifecycleService and
    // no androidx.webkit usage anywhere (WebView/CookieManager are framework
    // android.webkit). R8 stripped them from release anyway; this also
    // shrinks debug APKs and the dependency graph.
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

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
