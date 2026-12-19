plugins {
    id("com.android.application")
}

android {
    namespace = "com.dshmobile.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.dshmobile.app"
        minSdk = 26
        // targetSdk 升级为 36（Android 16）：真 chroot（KernelSU / su）不受
        // untrusted_app 私有目录 exec 限制，并完整适配 Android 15/16 Edge-to-Edge 与前台服务规范。
        // 注意：非 root 设备回退 proot 时，Android 10+ SELinux 会限制从 filesDir 直接 exec proot。
        targetSdk = 36
        versionCode = 10463
        versionName = "1.0.46-Release"
    }

    lint {
        abortOnError = false
        disable += setOf("ExpiredTargetSdkVersion", "OldTargetApi")
    }

    signingConfigs {
        create("release") {
            storeFile = file("../dsh-mobile.keystore")
            storePassword = "dshmobile2026"
            keyAlias = "dshmobile"
            keyPassword = "dshmobile2026"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
