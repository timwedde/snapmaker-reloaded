plugins { alias(libs.plugins.kotlin.jvm); `java-test-fixtures` }
kotlin { jvmToolchain(27); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
dependencies {
    implementation(project(":machine"))
    implementation(project(":job-runtime"))
    testFixturesApi(libs.coroutines.core)
    testFixturesImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    implementation(libs.coroutines.core)
}
