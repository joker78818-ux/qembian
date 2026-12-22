// qembian 9210 for Android (android-9210/README.md): the Nokia 9210 Communicator (RAE-3, EKA1) with
// QEMU in libqemu-ngage.so; one app, one Activity.
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "qembian-9210"
include(":app")
