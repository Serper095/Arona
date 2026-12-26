import com.android.build.gradle.internal.api.BaseVariantOutputImpl

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    sourceSets.getByName("main") {
        setRoot("src/companion")
        java.setSrcDirs(listOf("src/companion/kotlin"))
    }
    namespace = "com.shittim.arona"
    compileSdk = 35

    // Нативный движок llama.cpp (JNI): NDK 27 (16 КБ-выравнивание) + CMake, только arm64-v8a.
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.shittim.arona"
        minSdk = 33
        targetSdk = 35
        versionCode = 6
        versionName = "3.2"

        ndk {
            abiFilters += if (project.hasProperty("arona.emulator")) "x86_64" else "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += listOf(
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DARONA_VULKAN=" + (if (project.hasProperty("arona.vulkan"))
                        project.property("arona.vulkan").toString() else if (project.hasProperty("arona.emulator")) "OFF" else "OFF"),
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    "-DANDROID_STL=c++_shared",
                    "-DCMAKE_MAKE_PROGRAM=" + (System.getenv("ANDROID_HOME")
                        ?.let { it + "/cmake/3.22.1/bin/ninja" + (if (System.getProperty("os.name").startsWith("Windows")) ".exe" else "") } ?: "ninja")
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    androidResources { noCompress += listOf("onnx", "ogg", "wav", "zip") }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    // Имя выходного APK: Arona_ShittimChest.apk (для любого buildType)
    applicationVariants.configureEach {
        outputs.configureEach {
            (this as? BaseVariantOutputImpl)?.outputFileName =
                "Arona_ShittimChest.apk"
        }
    }
}

dependencies {
    implementation(files("libs/sherpa.aar"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel:2.8.4")
    // lifecycleScope + Dispatchers.IO/Main для асинхронной загрузки модели.
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
