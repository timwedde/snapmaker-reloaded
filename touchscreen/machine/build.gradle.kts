plugins { alias(libs.plugins.kotlin.jvm) }
kotlin { jvmToolchain(27); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(libs.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

tasks.register<JavaExec>("inspectTrace") {
    group = "verification"
    description = "Decode a local capture without opening any controller transport."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.snapmaker.reloaded.machine.InspectTraceKt")
    doFirst { args(requireNotNull(project.findProperty("trace")) { "Supply -Ptrace=/absolute/path/to/capture.trace" }.toString()) }
}

tasks.register<JavaExec>("inspectBundle") {
    group = "verification"
    description = "Read-only local bundle format/checksum inspection; never installs or flashes."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.snapmaker.reloaded.firmware.InspectBundleKt")
    doFirst { args(requireNotNull(project.findProperty("bundle")) { "Supply -Pbundle=/absolute/path/to/bundle.bin" }.toString()) }
}
