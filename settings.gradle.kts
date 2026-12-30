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

rootProject.name = "RicogateMcpAndroid"
include(":core", ":app")
project(":core").projectDir = file("modules/core")
project(":app").projectDir = file("modules/app")
