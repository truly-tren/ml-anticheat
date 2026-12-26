pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/")
        maven("https://repo.papermc.io/repository/maven-public/")
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "ml-anticheat"

include("core", "paper", "fabric")
