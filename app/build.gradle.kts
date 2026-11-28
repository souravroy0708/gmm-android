plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Push notifications need app/google-services.json (Firebase). Without it the app builds and works, just without pushes.
if (file("google-services.json").exists()) apply(plugin = "com.google.gms.google-services")

// Pilot builds on GitHub Actions are signed with YOUR key (from repository secrets), so every new
// APK installs as an update over the previous one. Without the secrets it falls back to the debug key.
val releaseKeystore: String? = System.getenv("GMM_KEYSTORE_PATH")
val buildNumber: Int = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

// Live Django server. Override without editing code:  ./gradlew assembleRelease -PGMM_SERVER=https://your.domain
val liveServer: String = (project.findProperty("GMM_SERVER") as String?) ?: "https://shop.gmmdistributors.xyz"
// Static catalog feeds (CSV pack: manifest.json + CSVs), tried in order. They let the shop update prices and
// photos while the Django backend is down. Put an independent host FIRST (GitHub Pages / Cloudflare Pages / R2),
// the Django media copy (written automatically on every admin save) second. Override without editing code:
//   ./gradlew bundleRelease -PGMM_CATALOG_FEEDS=https://<you>.github.io/gmm-catalog/,https://shop.gmmdistributors.xyz/media/catalog-pack/
val catalogFeeds: String = (project.findProperty("GMM_CATALOG_FEEDS") as String?)?.takeIf { it.isNotBlank() }
    ?: System.getenv("GMM_CATALOG_FEEDS")?.takeIf { it.isNotBlank() }
    ?: "$liveServer/media/catalog-pack/"
// Debug builds default to the laptop running `python manage.py runserver 0.0.0.0:8000`
// (10.0.2.2 = the host machine from the Android emulator). Change in Profile -> Developer: server.
val debugServer: String = (project.findProperty("GMM_DEBUG_SERVER") as String?) ?: "http://10.0.2.2:8000"

android {
    namespace = "com.gmmdistributors.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.gmmdistributors.app"
        minSdk = 26
        targetSdk = 36
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
        // Ship only the languages the app speaks: drops ~80 unused translations from AndroidX libraries.
        androidResources { localeFilters += listOf("en", "bn") }
        buildConfigField("String", "OWNER_WHATSAPP", "\"919083732101\"")
        buildConfigField("String", "SUPPORT_PHONE", "\"9083732101\"")
        buildConfigField("String", "SUPPORT_EMAIL", "\"ray.chikur@gmail.com\"")
        buildConfigField("String", "CATALOG_FEEDS", "\"$catalogFeeds\"")
    }

    signingConfigs {
        create("release") {
            if (releaseKeystore != null) {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("GMM_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("GMM_KEY_ALIAS")
                keyPassword = System.getenv("GMM_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            manifestPlaceholders["cleartext"] = "true"   // allows http:// to local Django runserver on Wi-Fi
            buildConfigField("String", "DEFAULT_SERVER", "\"$debugServer\"")
        }
        release {
            manifestPlaceholders["cleartext"] = "false"  // HTTPS only
            buildConfigField("String", "DEFAULT_SERVER", "\"$liveServer\"")
            signingConfig = if (releaseKeystore != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources {
            excludes += listOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/*.version", "DebugProbesKt.bin", "/kotlin/**", "/META-INF/*.kotlin_module")
        }
    }
    bundle {
        // Play delivers only the screen density and CPU each phone needs; keep all languages in the base
        // so switching বাংলা / English inside the app always works.
        language { enableSplit = false }
    }
    lint {
        htmlReport = true
        xmlReport = false
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.splashscreen)
    debugImplementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.coroutines.android)
    implementation(libs.work.runtime.ktx)
    implementation(libs.play.app.update.ktx)  // Google Play in-app updates (mandatory update)
    // Play's update library pulls in an ancient Fragment (1.0) transitively; the Activity Result APIs
    // (photo picker, update flow) need >= 1.3. Pin a current one (R8 removes what we do not use).
    implementation(libs.fragment)
    implementation(libs.play.review.ktx)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)  // push: campaigns from the admin + instant order updates  // Google Play in-app review (asked once, after a delivered order)
}
