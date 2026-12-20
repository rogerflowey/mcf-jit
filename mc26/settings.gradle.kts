pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/")
        maven("https://maven.kikugie.dev/releases")
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("dev.kikugie.stonecutter") version "0.10.1"
}

rootProject.name = "mcf-jit-mc26"

include(":mcf-ir")
include(":mcf-brigadier-frontend")
include(":mcf-jit-codegen")
include(":mcf-jit-runtime")
include(":datapack-turbo-common")
project(":mcf-ir").projectDir = file("../mcf-ir")
project(":mcf-brigadier-frontend").projectDir = file("../mcf-brigadier-frontend")
project(":mcf-jit-codegen").projectDir = file("../mcf-jit-codegen")
project(":mcf-jit-runtime").projectDir = file("../mcf-jit-runtime")
project(":datapack-turbo-common").projectDir = file("../datapack-turbo-common")

include(":datapack-turbo")
include(":fabric")

stonecutter {
    shared {
        versions("26.1.2", "26.3", "26.4.1")
        vcsVersion = "26.4.1"
    }
    create(":datapack-turbo")
    create(":fabric")
}
