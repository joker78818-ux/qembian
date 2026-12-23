// qembian N70 for Android (android-n70/README.md): the Nokia N70 (RM-84, EKA1) with
// QEMU in libqemu-ngage.so; one app, one Activity.
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "qembian-n70"
include(":app")
