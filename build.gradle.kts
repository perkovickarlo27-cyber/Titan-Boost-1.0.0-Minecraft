plugins {
    java
}

group = "dev.titanboost"
version = "1.0.0"

repositories {
    maven("https://maven.fabricmc.net/") { name = "FabricMC" }
    mavenCentral()
}

val loaderVersion = "0.20.1"
val fabricApiVersion = "0.169.4+26.3"

dependencies {
    // Compile-time only: Fabric Loader + selected Fabric API modules (runtime optional).
    compileOnly("net.fabricmc:fabric-loader:$loaderVersion")
    compileOnly("net.fabricmc.fabric-api:fabric-resource-loader-v1:3.1.3+67333dbc5d")
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 25
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed", "skipped")
        summary { setSummaryOnly() }
    }
}

tasks.jar {
    archiveBaseName.set("TitanBoost-Pro-26.3")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes(
            "Specification-Title" to "TitanBoost Pro",
            "Specification-Version" to project.version,
            "Implementation-Title" to "TitanBoostPro",
            "Implementation-Version" to project.version
        )
    }
}
