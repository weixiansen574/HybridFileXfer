pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven("https://jitpack.io")
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

rootProject.name = "HybridFileXfer"

include(
    ":core",
    ":pc-engine",
    ":pc-shell",
    ":android",
    ":shizuku-aidl",
    ":shizuku-shared",
    ":shizuku-api",
    ":shizuku-provider"
)

project(":android").projectDir = file("HybridFileXfer-Android/app")
project(":shizuku-aidl").projectDir = file("third_party/shizuku-api/aidl")
project(":shizuku-shared").projectDir = file("third_party/shizuku-api/shared")
project(":shizuku-api").projectDir = file("third_party/shizuku-api/api")
project(":shizuku-provider").projectDir = file("third_party/shizuku-api/provider")
