plugins {
    id("com.android.application")
}

android {
    namespace = "com.gongmi.fancontrol"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.gongmi.fancontrol"
        minSdk = 35
        targetSdk = 36
        versionCode = 8
        versionName = "0.3.4"
    }

    // 固定 debug 签名：CI 每次构建都用同一把 key，APK 可以 install -r 覆盖升级，
    // 应用 UID 不变，Magisk 的 su 授权（按 uid 持久化）也就不会被重置。
    signingConfigs {
        create("stableDebug") {
            storeFile = rootProject.file("keystore/debug.p12")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storeType = "PKCS12"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("stableDebug")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all {
            it.testLogging { events("passed", "skipped", "failed") }
        }
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    testImplementation("junit:junit:4.13.2")
}
