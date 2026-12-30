import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.mangalivetranslate"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mangalivetranslate"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "1.3.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val ciKeystorePath = System.getenv("DEBUG_KEYSTORE_PATH")
    val ciKeystorePassword = System.getenv("DEBUG_KEYSTORE_PASSWORD")
    val ciKeyAlias = System.getenv("DEBUG_KEY_ALIAS")
    val ciKeyPassword = System.getenv("DEBUG_KEY_PASSWORD")

    signingConfigs {
        getByName("debug") {
            if (!ciKeystorePath.isNullOrBlank() &&
                !ciKeystorePassword.isNullOrBlank() &&
                !ciKeyAlias.isNullOrBlank() &&
                !ciKeyPassword.isNullOrBlank() &&
                file(ciKeystorePath).exists()
            ) {
                storeFile = file(ciKeystorePath)
                storePassword = ciKeystorePassword
                keyAlias = ciKeyAlias
                keyPassword = ciKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)

    // Bundled offline Japanese OCR (no runtime download required)
    implementation(libs.mlkit.text.recognition.japanese)

    // On-device translation (ja -> en, one-time ~30 MB download then 100% offline)
    implementation(libs.mlkit.translate)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
