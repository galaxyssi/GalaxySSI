pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri("https://build-artifacts.signal.org/libraries/maven/") } }
            filter { includeGroup("org.signal") }
        }
        mavenCentral()
    }
}

rootProject.name = "galaxyssi-link-sidecar"
