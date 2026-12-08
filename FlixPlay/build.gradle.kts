plugins {
    id("com.android.library")
}

cloudstream {
    version = 8
    description = "Movies and series from flixplay.site.je"
    language = "en"
    authors = listOf("rpgamerzn")
    status = 1
    tvTypes = listOf("Movies", "Series")
    iconUrl = "https://www.google.com/s2/favicons?domain=flixplay.site.je&sz=256"
}

dependencies {
    val cloudstream by configurations
    cloudstream("com.lagradost:cloudstream3:pre-release")

    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.16.0")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.16.0")
}
