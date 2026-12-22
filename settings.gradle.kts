// Maven Central limits how much shared build machines may download and answers "429 Too Many
// Requests" beyond that, which fails the build. Google's copy of Maven Central is asked first, so
// most requests never reach Maven Central. Anything the copy lacks still comes from there.
pluginManagement {
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralCopy" }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralCopy" }
        mavenCentral()
    }
}
rootProject.name = "face-security"
include(":app")
