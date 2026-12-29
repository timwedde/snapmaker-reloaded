plugins { alias(libs.plugins.kotlin.jvm) }
kotlin { jvmToolchain(27); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
dependencies {
    implementation(project(":protocol"))
    implementation(project(":controller-runtime"))
    implementation(libs.coroutines.core)
    implementation(libs.ktor.cio)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(project(":simulator"))
}
