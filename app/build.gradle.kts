plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.fablefourty.localserver"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.fablefourty.localserver"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        ndk {
            abiFilters += "arm64-v8a"
        }

        // URL rootfs di-inject CI (-ProotfsUrl=...). Default: Release terbaru repo ini.
        val rootfsUrl = (project.findProperty("rootfsUrl") as String?)
            ?: "https://github.com/Xnude/fable-fourty-local-server/releases/latest/download/rootfs-arm64.tar.xz"
        buildConfigField("String", "ROOTFS_URL", "\"$rootfsUrl\"")
        buildConfigField("String", "OMP_VERSION", "\"1.6.7.3218\"")
        buildConfigField("String", "PROOT_VERSION", "\"5.5.0\"")
    }

    buildFeatures {
        buildConfig = true
    }

    // Signing release dari env (diisi CI dari GitHub Secrets).
    // Kalau env kosong -> fallback ke debug signing supaya build tetap jalan.
    val hasKeystore = System.getenv("KEYSTORE_PATH") != null
    signingConfigs {
        if (hasKeystore) {
            create("release") {
                storeFile = file(System.getenv("KEYSTORE_PATH"))
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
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
        jniLibs {
            // Wajib: libproot.so + libproot-loader.so harus di-extract ke
            // nativeLibraryDir saat install, karena Android 10+ melarang
            // exec binary dari filesDir.
            useLegacyPackaging = true
        }
    }

    ndkVersion = "29.0.14206865"
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    // XZ decoder untuk extract rootfs-arm64.tar.xz (tanpa binary tar native).
    implementation("org.tukaani:xz:1.9")
}
