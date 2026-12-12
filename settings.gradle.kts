pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://maven.fabricmc.net/")
        maven("https://repo.codemc.io/repository/relativitymc/")
    }
}

rootProject.name = "chunkyborder"

sequenceOf(
    "common",
    "bukkit",
    "paper",
    "fabric",
    "forge",
    "neoforge"
).forEach {
    include("${rootProject.name}-$it")
    project(":${rootProject.name}-$it").projectDir = file(it)
}
