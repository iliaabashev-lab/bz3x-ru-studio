plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ru.bz3x.assistant"
    compileSdk = 34
    // Классы машины (CarPropertyManager) берутся из библиотеки android.car самой магнитолы.
    useLibrary("android.car")

    defaultConfig {
        applicationId = "ru.bz3x.assistant"
        // Магнитола: Android 11 (API 30). Студия не принимает набор с minSdk выше 30.
        minSdk = 30
        targetSdk = 30
        versionCode = (System.getenv("TOY_VERSION_CODE") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("TOY_VERSION_CODE") ?: "0")
        // Машине нужен только arm64-v8a. Облачный двойник на x86_64 собирает себе APK
        // с TOY_ABIS=arm64-v8a,x86_64: код тот же, добавляется библиотека под его процессор.
        ndk { abiFilters += (System.getenv("TOY_ABIS") ?: "arm64-v8a").split(",") }
    }

    // Ключ подписи создаётся в сборке GitHub Actions и в репозиторий не попадает.
    signingConfigs {
        create("release") {
            storeFile = System.getenv("TOY_KEYSTORE")?.let { file(it) }
            storePassword = System.getenv("TOY_KEYSTORE_PASS")
            keyAlias = "toy"
            keyPassword = System.getenv("TOY_KEYSTORE_PASS")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // Модели читаются прямо из APK: без сжатия они не распаковываются в память лишний раз.
    androidResources { noCompress += listOf("onnx", "wav") }
    packaging { jniLibs { useLegacyPackaging = false } }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
