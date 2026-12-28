dependencies {
    implementation(project(":verifier-api"))
    compileOnly("io.papermc.paper:paper-api:${property("paperVersion")}")
    compileOnly("org.ow2.asm:asm:9.8")
    compileOnly("com.github.retrooper:packetevents-spigot:${property("packetEventsVersion")}")

    testImplementation("io.papermc.paper:paper-api:${property("paperVersion")}")
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.ow2.asm:asm:9.8")
    testImplementation("com.google.code.gson:gson:2.11.0")
    testImplementation("org.yaml:snakeyaml:2.2")
    testImplementation("org.xerial:sqlite-jdbc:3.49.1.0")
}

tasks {
    processResources {
        val props = mapOf("version" to project.version)
        inputs.properties(props)
        filesMatching("paper-plugin.yml") { expand(props) }
        // Mã bot Node.js đi kèm trong JAR, được giải nén vào plugins/AetherisVerifier/bots/
        from(rootProject.file("verifier-bots")) {
            include("bot.js", "lib.js", "package.json", "package-lock.json")
            into("bots")
        }
    }
    jar {
        archiveBaseName.set("AetherisVerifier")
        // verifier-api được gộp vào JAR plugin, AntiCheat chỉ cần compileOnly
        from(project(":verifier-api").sourceSets["main"].output)
    }
    test { useJUnitPlatform() }
}
