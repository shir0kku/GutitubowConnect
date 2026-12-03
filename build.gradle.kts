plugins {
    java
    id("com.gradleup.shadow") version "9.6.1"
}

group = "com.gutitubow"
version = "1.0.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.273-stable")
    compileOnly("org.apache.logging.log4j:log4j-core:2.26.0")

    implementation("org.postgresql:postgresql:42.7.5")
    implementation("com.zaxxer:HikariCP:6.2.1")
    implementation("net.dv8tion:JDA:5.3.2") {
        exclude(module = "opus-java")
        exclude(module = "tink")
    }

    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
}

tasks.shadowJar {
    archiveClassifier.set("")
    mergeServiceFiles()
    relocate("com.zaxxer.hikari", "com.gutitubow.connect.libs.hikari")
    relocate("net.dv8tion.jda", "com.gutitubow.connect.libs.jda")
    relocate("okhttp3", "com.gutitubow.connect.libs.okhttp3")
    relocate("okio", "com.gutitubow.connect.libs.okio")
    relocate("com.fasterxml.jackson", "com.gutitubow.connect.libs.jackson")
    relocate("com.neovisionaries.ws", "com.gutitubow.connect.libs.nvws")
    relocate("gnu.trove", "com.gutitubow.connect.libs.trove")
    relocate("org.apache.commons.collections4", "com.gutitubow.connect.libs.collections4")
}

tasks.build {
    dependsOn(tasks.shadowJar)
}
