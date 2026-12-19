pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/")
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "mcf-jit"

include(":mcf-ir")
include(":mcf-jit-codegen")
include(":datapack-turbo-1.20.1")
include(":fabric-1.20.1")
include(":datapack-turbo-1.21.11")
include(":fabric-1.21.11")
