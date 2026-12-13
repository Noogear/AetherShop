plugins {
    id("com.aether.library")
}

dependencies {
    compileOnlyApi(libs.paper.api)
    api(libs.aether.economy)
}
