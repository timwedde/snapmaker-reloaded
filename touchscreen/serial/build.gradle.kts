plugins { alias(libs.plugins.android.library) }
android {
    namespace = "dev.snapmaker.reloaded.serial"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildToolsVersion = "37.0.0"
    ndkVersion = libs.versions.ndk.get()
    defaultConfig { minSdk = 29; consumerProguardFiles("consumer-rules.pro"); ndk { abiFilters += "armeabi-v7a" } }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "4.1.2" } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    lint {
        warningsAsErrors = true
        // This APK targets the Artisan's verified ARM32 appliance, not ChromeOS.
        disable += "ChromeOsAbiSupport"
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
