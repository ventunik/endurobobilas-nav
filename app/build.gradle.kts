plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.endurobobilas.nav"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.endurobobilas.nav"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.3.0"
    }

    // One shared signing key kept in the project, so every build (and every
    // colleague's tablet) can install updates over the previous version.
    // Fine for sideloading; a Play Store release would need a private key.
    signingConfigs {
        create("shared") {
            storeFile = file("endurobobilas.keystore")
            storePassword = "endurobobilas"
            keyAlias = "endurobobilas"
            keyPassword = "endurobobilas"
        }
    }

    // The keystore is not in the Git repository. Without it (fresh clone) the
    // build still works but is signed with the Android debug key, so it will
    // NOT install as an update over the riders' tablets' copy.
    val hasSharedKey = file("endurobobilas.keystore").exists()
    if (!hasSharedKey) logger.warn("endurobobilas.keystore missing - signing with the debug key")

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (hasSharedKey) "shared" else "debug")
        }
        debug {
            if (hasSharedKey) signingConfig = signingConfigs.getByName("shared")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    implementation("org.osmdroid:osmdroid-mapsforge:6.1.20")
    implementation("androidx.car.app:app:1.4.0")
    testImplementation("junit:junit:4.13.2")
}
