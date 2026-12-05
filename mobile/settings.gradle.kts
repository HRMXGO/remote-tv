pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "remotetv-mobile"
include(":shared")
// Other lanes append their module includes below this line.
include(":androidApp")
