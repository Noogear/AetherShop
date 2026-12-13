pluginManagement {
    val lib = listOf(file(".ci-aetherlib"), file("../.ci-aetherlib"), file("../AetherLib"))
        .first { it.resolve("build-logic/settings.gradle.kts").isFile }
    includeBuild(lib.resolve("build-logic"))
    settings.extra["aetherLibDir"] = lib
}

rootProject.name = "AetherShop"
include("api", "engine", "plugin")

val aetherLibDir = extra["aetherLibDir"] as File
includeBuild(aetherLibDir)
if (file("../AetherEconomy/settings.gradle.kts").isFile) {
    includeBuild("../AetherEconomy")
}
if (file("../AetherChests/settings.gradle.kts").isFile) {
    includeBuild("../AetherChests")
}

dependencyResolutionManagement {
    versionCatalogs {
        create("libs") { from(files(aetherLibDir.resolve("gradle/libs.versions.toml"))) }
    }
}
