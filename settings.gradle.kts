rootProject.name = "sparrow-server"

// Use a sibling Sonic checkout for development, or an explicitly isolated checkout.
val sonicDirectory = file(providers.gradleProperty("sparrowSonicDir").getOrElse("../sparrow-sonic"))
if (sonicDirectory.resolve("settings.gradle.kts").isFile) {
    includeBuild(sonicDirectory)
}
