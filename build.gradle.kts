plugins {
    id("com.aether.java25") apply false
    id("com.aether.library") apply false
    id("com.aether.plugin") apply false
    id("com.aether.purity")
}

allprojects {
    group = "com.aether.shop"
    version = providers.gradleProperty("version").orElse("0.1.0").get()

    repositories {
        mavenLocal()
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://repo.codemc.io/repository/maven-releases/")
        maven("https://repo.momirealms.net/releases/")
        maven("https://repo.momirealms.net/snapshots/")
        maven("https://repo.extendedclip.com/releases/")
    }
}

aetherPurity {
    forbiddenApiImportPrefixes.set(listOf("com.aether.shop.engine.", "com.aether.shop.plugin."))
}
