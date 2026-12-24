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

// Shared MC-version-independent core (Java 21+, P0: MC 1.20.1 isolated on branch legacy/mc-1.20.1)
include(":mcf-ir")
include(":mcf-brigadier-frontend")
include(":mcf-jit-codegen")
include(":mcf-jit-runtime")
include(":datapack-turbo-common")

// Transition LTS (MC 1.20.4 & 1.21.1 - 1.21.11)
include(":datapack-turbo")
include(":fabric")

stonecutter {
    shared {
        versions("1.20.4", "1.21.1", "1.21.4", "1.21.8", "1.21.11")
        vcsVersion = "1.21.11"
    }
    create(":datapack-turbo")
    create(":fabric")
}
