plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ksFile = file(System.getenv("KEYSTORE_PATH") ?: "release.keystore")
val ksPassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
val ksAlias = System.getenv("KEY_ALIAS") ?: ""
val ksKeyPassword = System.getenv("KEY_PASSWORD") ?: ""
val hasKeystore = ksFile.exists()

android {
    namespace = "com.mdkdw1.ytprivateuploader"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mdkdw1.ytprivateuploader"
        minSdk = 26
        targetSdk = 35
        versionCode = 102
        versionName = "1.02"
    }

    signingConfigs {
        if (hasKeystore) {
            create("release") {
                storeFile = ksFile
                storePassword = ksPassword
                storeType = "PKCS12"
                keyAlias = ksAlias
                keyPassword = ksKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            if (hasKeystore) signingConfig = signingConfigs.getByName("release")
        }
        release {
            if (hasKeystore) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.google.android.gms:play-services-auth:21.2.0")
}
