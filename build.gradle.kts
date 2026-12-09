plugins {
    application
}

group = "com.sidpatchy.sparrow"

repositories {
    mavenCentral()
    mavenLocal()
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

dependencies {
    implementation("io.javalin:javalin:7.3.0")
    implementation("com.nimbusds:oauth2-oidc-sdk:11.39.1")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.0")
    implementation("org.xerial:sqlite-jdbc:3.54.1.0")
    runtimeOnly("org.postgresql:postgresql:42.7.15")
    implementation("org.apache.lucene:lucene-core:10.6.0")
    implementation("net.jthink:jaudiotagger:3.0.1")
    implementation("com.ibm.icu:icu4j:78.1")
    implementation("com.sidpatchy.sparrow:sonic-core:0.1.0-SNAPSHOT")
    runtimeOnly("org.apache.logging.log4j:log4j-slf4j2-impl:2.26.1")
    runtimeOnly("org.apache.logging.log4j:log4j-jul:2.26.1")
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testImplementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.23.0")
    testImplementation("com.networknt:json-schema-validator:2.0.8")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("com.sidpatchy.sparrow.server.Main")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED",
        "-Djava.util.logging.manager=org.apache.logging.log4j.jul.LogManager")
}

tasks.processResources {
    from("openapi.yaml")
}

tasks.test {
    environment("SPARROW_OFFLINE", "true")
    environment("SPARROW_PODCAST_DIR", layout.buildDirectory.dir("test-podcasts").get().asFile.absolutePath)
    useJUnitPlatform()
    jvmArgs(application.applicationDefaultJvmArgs)
}
