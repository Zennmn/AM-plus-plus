pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "AMPlusPlus"
include(":app")
include(":backdrop", ":glass")
include(":player")
include(":core", ":host-api", ":hook-runtime", ":host-applemusic", ":lyrics", ":automix")
include(":plugin-api", ":plugin-runtime")
