pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/")
        maven("https://maven.kikugie.dev/releases")
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("dev.kikugie.stonecutter") version "0.7.11"
}

rootProject.name = "mcf-jit"

include(":mcf-ir")
include(":mcf-jit-codegen")
include(":datapack-turbo-1.20.1")
include(":fabric-1.20.1")
include(":datapack-turbo")
include(":fabric")

stonecutter {
    shared {
        versions("1.21.1", "1.21.4", "1.21.8", "1.21.11")
        vcsVersion = "1.21.11"
    }
    create(":datapack-turbo")
    create(":fabric")
}
