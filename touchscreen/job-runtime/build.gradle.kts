plugins { alias(libs.plugins.kotlin.jvm) }
kotlin { jvmToolchain(27); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
dependencies {
    api(project(":jobs"))
    api(project(":protocol"))
    api(project(":controller-api"))
    api(project(":controller-runtime"))
    implementation(project(":machine"))
    implementation(libs.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
