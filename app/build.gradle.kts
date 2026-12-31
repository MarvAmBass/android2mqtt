import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

// Release signing is optional. CI provides it through environment variables;
// F-Droid signs with its own key and never reads this. Without it the release
// build stays unsigned and `assembleDebug` is what you install by hand.
val keystoreFile: File? = System.getenv("ANDROID2MQTT_KEYSTORE")?.let { file(it) }
    ?.takeIf { it.exists() }

android {
    namespace = "io.github.marvambass.android2mqtt"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.marvambass.android2mqtt"
        // Android 9 (Pie). Low enough to cover phones that never got a
        // newer release, which is exactly the kind of device that ends up
        // living on a charger as a sensor.
        minSdk = 28
        targetSdk = 35
        versionCode = 3
        versionName = "0.1.2"
    }

    if (keystoreFile != null) {
        signingConfigs {
            create("release") {
                storeFile = keystoreFile
                storePassword = System.getenv("ANDROID2MQTT_STORE_PASSWORD")
                keyAlias = System.getenv("ANDROID2MQTT_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID2MQTT_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // Without R8 the Kotlin standard library alone makes the APK about
            // 2.5 MB; shrinking it away brings the whole app back under half a
            // megabyte, which is the point of having no dependencies.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (keystoreFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // Everything else is fixed rather than hidden; there is deliberately no
        // lint baseline, because a baseline turns new problems into old ones.
        disable += setOf(
            // Intentional, and the whole point of the feature: without a Doze
            // exemption Android suspends the collector and the values silently
            // stop updating. This rule exists to enforce a Google Play policy,
            // and the app is not distributed through Play.
            "BatteryLife",
            // targetSdk stays at 35 on purpose: moving it up activates new
            // platform behaviour that cannot be verified without a device to
            // test on, and nothing here needs a newer target.
            "OldTargetApi",
            // The two main actions are ordinary buttons, not a button bar.
            "ButtonStyle",
            // Lint advises merging mipmap-anydpi-v26 into mipmap-anydpi since
            // minSdk is 28. That advice is wrong here: AAPT2 then fails with
            // "resource mipmap/ic_launcher not found", because an anydpi
            // resource with no density sibling does not resolve. Verified by
            // trying it.
            "ObsoleteSdkInt",
        )
        warningsAsErrors = false
        abortOnError = true
    }

    dependenciesInfo {
        // F-Droid rejects the Google-signed dependency blob in the APK.
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    // Nothing ships in the APK. JUnit is test-only: the hand-written MQTT
    // packet encoder is exactly the kind of code that needs tests.
    testImplementation(libs.junit)
}
