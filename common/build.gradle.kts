repositories {
    maven("https://repo.mikeprimm.com")
    maven("https://jitpack.io")
    exclusiveContent {
        forRepository { maven("https://api.modrinth.com/maven") }
        filter { includeGroup("maven.modrinth") }
    }
}

dependencies {
    compileOnly(libs.dynmap)
    compileOnly(libs.bluemap)
    compileOnly(libs.squaremap)
    compileOnly(libs.pl3xmap)
}

tasks {
    processResources {
        val properties = mapOf(
            "version" to project.version,
            "target" to libs.versions.chunky.asProvider().get()
        )
        inputs.properties(properties)
        filesMatching("version.properties") {
            expand(properties)
        }
    }
}
