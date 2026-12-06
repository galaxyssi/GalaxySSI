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
        exclusiveContent {
            forRepository { maven { url = uri("https://build-artifacts.signal.org/libraries/maven/") } }
            filter { includeGroup("org.signal") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "GalaxySSI"
include(":app")
include(":llama-runtime")
include(":collaboration-core")
include(":paho-runtime")
project(":collaboration-core").projectDir = file("../shared/collaboration-core")
