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
include(":mcf-jit-codegen")
project(":mcf-ir").projectDir = file("../mcf-ir")
project(":mcf-jit-codegen").projectDir = file("../mcf-jit-codegen")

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
