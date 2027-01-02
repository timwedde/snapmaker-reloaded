plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}
android {
    namespace = "dev.snapmaker.reloaded.touchscreen"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildToolsVersion = "37.0.0"
    ndkVersion = libs.versions.ndk.get()
    defaultConfig {
        applicationId = "dev.snapmaker.reloaded"
        minSdk = 29
        targetSdk = 37
        versionCode = 62
        versionName = "1.0.0"
    }
    androidResources { localeFilters += "en" }
    flavorDimensions += "connection"
    productFlavors {
        create("machine") {
            dimension = "connection"
            ndk { abiFilters += "armeabi-v7a" }
        }
        create("simulator") {
            dimension = "connection"
            applicationIdSuffix = ".simulator"
        }
    }
    sourceSets.getByName("machine").assets.srcDir("../../packaging/keys")
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            applicationIdSuffix = ".benchmark"
            matchingFallbacks += "release"
        }
    }
    buildFeatures { compose = true }
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    lint {
        warningsAsErrors = true
        // This APK targets the Artisan's verified ARM32 appliance, not ChromeOS.
        disable += "ChromeOsAbiSupport"
        // Versions are deliberately pinned and upgraded together after validation.
        disable += setOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable")
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(project(":machine"))
    implementation(project(":jobs"))
    implementation(project(":remote"))
    "machineImplementation"(project(":serial"))
    "simulatorImplementation"(project(":simulator"))
    implementation(project(":job-runtime"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.androidx.core)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.coroutines.android)
    debugImplementation(libs.compose.tooling)
    debugImplementation(libs.compose.test.manifest)
    testImplementation(project(":simulator"))
    testImplementation(testFixtures(project(":simulator")))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.compose.test)
}

composeCompiler {
    if (providers.gradleProperty("composeReports").orNull == "true") {
        reportsDestination = layout.buildDirectory.dir("reports/compose")
        metricsDestination = layout.buildDirectory.dir("reports/compose")
    }
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose-stability.conf"))
}

tasks.register("verifyConnectionDependencies") {
    group = "verification"
    description = "Keeps synthetic controller and physical serial implementations in their own APK flavors."
    doLast {
        for (flavor in listOf("machine", "simulator")) for (type in listOf("Debug", "Benchmark")) {
            val name = "${flavor}${type}RuntimeClasspath"
            val projects = configurations.getByName(name).incoming.resolutionResult.allComponents.mapNotNull {
                (it.id as? org.gradle.api.artifacts.component.ProjectComponentIdentifier)?.projectPath
            }.toSet()
            val forbidden = if (flavor == "machine") ":simulator" else ":serial"
            check(forbidden !in projects) { "$forbidden leaked into $name" }
        }
    }
}

// Robolectric loads its graphics and TLS JNI libraries in the test JVM.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (name == "testSimulatorDebugUnitTest") {
        // Shared flavor-independent unit tests in src/test already execute in testMachineDebugUnitTest.
        val sharedRoot = layout.projectDirectory.dir("src/test/java")
        val sharedExcludes = mutableListOf<String>()
        fileTree(sharedRoot) { include("**/*Test.kt", "**/*Test.java") }.visit {
            if (!isDirectory) {
                val stem = relativePath.pathString.substringBeforeLast('.')
                sharedExcludes += "$stem.class"
                sharedExcludes += "$stem\$*.class"
            }
        }
        exclude(sharedExcludes)
    }
}
