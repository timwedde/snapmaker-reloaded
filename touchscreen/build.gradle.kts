plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

// Include the failed assertion and coroutine call site in the release log.
subprojects {
    tasks.withType<Test>().configureEach {
        testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

val nativeTestExecutable = layout.buildDirectory.file("native-tests/serial-port-test")
val compileSerialHostTest = tasks.register<Exec>("compileSerialHostTest") {
    val sources = listOf("serial/src/main/cpp/serial_port.cpp", "serial/src/test/native/serial_port_test.cpp")
    inputs.files(sources + "serial/src/main/cpp/serial_port.h")
    outputs.file(nativeTestExecutable)
    doFirst { nativeTestExecutable.get().asFile.parentFile.mkdirs() }
    commandLine(listOf("c++", "-std=c++17", "-Wall", "-Wextra", "-Werror", "-pthread",
        "-Iserial/src/main/cpp") + sources + listOf("-o", nativeTestExecutable.get().asFile.absolutePath))
}
val serialHostTest = tasks.register<Exec>("serialHostTest") {
    group = "verification"
    description = "Tests serial I/O against a local pseudo-terminal; never opens the machine."
    dependsOn(compileSerialHostTest)
    commandLine(nativeTestExecutable.get().asFile.absolutePath)
}
for (variant in listOf("Debug", "Benchmark")) {
    tasks.register("verify${variant}ApkIsolation") {
        group = "verification"
        description = "Checks that only the machine APK includes the serial transport."
        dependsOn(":app:assembleMachine$variant", ":app:assembleSimulator$variant")
        val type = variant.lowercase()
        doLast {
            for (flavor in listOf("machine", "simulator")) {
                val apk = file("app/build/outputs/apk/$flavor/$type/app-$flavor-$type.apk")
                java.util.zip.ZipFile(apk).use { zip ->
                    val entries = zip.entries().asSequence().toList()
                    val serial = entries.any { it.name.endsWith("/libartisan_serial.so") }
                    check(serial == (flavor == "machine")) { "Incorrect native transport in ${apk.name}" }
                    if (flavor == "simulator") {
                        for (entry in entries.filter { it.name.endsWith(".dex") }) {
                            val dex = zip.getInputStream(entry).use { it.readBytes().toString(Charsets.ISO_8859_1) }
                            check(!dex.contains("/dev/ttyMSM2")) { "Hardware device path leaked into ${apk.name}" }
                            check(!dex.contains("Ldev/snapmaker/reloaded/serial/SerialPort;")) { "Hardware class leaked into ${apk.name}" }
                        }
                    }
                }
            }
        }
    }
}

tasks.register("verifyApkIsolation") {
    group = "verification"
    dependsOn("verifyDebugApkIsolation", "verifyBenchmarkApkIsolation")
}

tasks.register("verifyRelease") {
    group = "verification"
    description = "Runs fast machine, controller and firmware checks and builds the optimized machine APK."
    dependsOn(":machine:test", ":protocol:test", ":controller-api:test", ":controller-runtime:test",
        ":firmware:test", serialHostTest, ":app:verifyConnectionDependencies", ":app:assembleMachineRelease")
}

tasks.register("verifyDebug") {
    group = "verification"
    description = "Builds and checks both debug APKs without ADB or device access."
    dependsOn("verifyDebugApkIsolation", ":app:verifyConnectionDependencies",
        ":app:lintMachineDebug", ":app:lintSimulatorDebug", ":serial:lintDebug",
        ":app:testMachineDebugUnitTest", ":app:testSimulatorDebugUnitTest",
        ":machine:test", ":protocol:test", ":simulator:test", ":jobs:test", ":job-runtime:test", ":controller-api:test", ":controller-runtime:test", ":firmware:test", ":remote:test", serialHostTest)
}

tasks.register("verify") {
    group = "verification"
    description = "Runs debug checks and verifies the optimized benchmark APKs."
    dependsOn("verifyDebug", "verifyApkIsolation")
}
