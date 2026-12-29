pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "SnapmakerReloaded"
include(":app", ":machine", ":serial", ":simulator", ":jobs", ":job-runtime", ":controller-api", ":controller-runtime", ":remote")
