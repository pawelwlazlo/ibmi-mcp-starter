plugins {
    application
}

group = "dev.wlazlo"
version = "0.1.0"

repositories {
    mavenCentral()
}

java {
    // Java 21 bytecode: runs on any JDK 21 or newer.
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    implementation("io.modelcontextprotocol.sdk:mcp:2.2.1")
    implementation("com.h2database:h2:2.5.252")
    implementation("net.sf.jt400:jt400:21.0.7")
    implementation("org.yaml:snakeyaml:2.5")
    implementation("org.slf4j:slf4j-simple:2.0.17")

    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass = "dev.ibmi.mcp.Main"
    applicationName = "ibmi-mcp-starter"
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 21
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial", "-Xlint:-processing"))
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed", "skipped")
    }
}

// Single runnable jar for MCP clients: java -jar build/libs/ibmi-mcp-starter-<version>-all.jar
val fatJar = tasks.register<Jar>("fatJar") {
    archiveClassifier = "all"
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes["Main-Class"] = "dev.ibmi.mcp.Main"
        attributes["Implementation-Title"] = "ibmi-mcp-starter"
        attributes["Implementation-Version"] = project.version
    }
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({
        configurations.runtimeClasspath.get().filter { it.name.endsWith(".jar") }.map { zipTree(it) }
    })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/versions/*/module-info.class", "module-info.class")
}

tasks.assemble {
    dependsOn(fatJar)
}
