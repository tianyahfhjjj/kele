plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tian.kele"
    compileSdk = 35
    // Must match the NDK installed by CI (.github/workflows/build.yml),
    // otherwise AGP looks for its own default NDK version to strip libbox.so.
    ndkVersion = "28.0.13004108"

    defaultConfig {
        applicationId = "com.tian.kele"
        // libbox main variant is built for Android API 24+.
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        // The CI builds libbox for arm64 only (see .github/workflows/build.yml).
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        debug {
            // Debug signing on purpose: free, no keystore to manage, and
            // upgrades keep working as long as every build uses this signing.
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // sing-box libbox (official upstream source, pinned version), built by CI
    // into app/libs/libbox.aar. Not committed to the repository.
    implementation(files("libs/libbox.aar"))
}
