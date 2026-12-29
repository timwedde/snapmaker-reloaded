plugins { alias(libs.plugins.kotlin.jvm) }
kotlin { jvmToolchain(27); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
dependencies {
    api(project(":machine"))
    testImplementation(libs.junit)
}

tasks.register<JavaExec>("inspectBundle") {
    group = "verification"
    description = "Read-only local bundle format/checksum inspection; never installs or flashes."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.snapmaker.reloaded.firmware.InspectBundleKt")
    doFirst { args(requireNotNull(project.findProperty("bundle")) { "Supply -Pbundle=/absolute/path/to/bundle.bin" }.toString()) }
}
