plugins {
    id("java-library")
    id("com.gradleup.shadow") version "9.6.1"
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.24"
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

version = "2.2"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.dmulloy2.net/repository/public/")
}

configurations.configureEach {
    // Paper 26.4 / 26.4.1 的 dev-bundle 自带 org.geysermc.configurate:configurate-yaml:4.3.0，
    // 该构件与 org.spongepowered:configurate-core 声明的 capability 完全相同，会与插件自带的
    // configurate 4.2.0 产生 capability 冲突而无法解析。插件自身使用并 relocate 打包 configurate，
    // 因此这里排除平台自带的副本，保持原有依赖与打包结构不变。
    exclude(group = "org.geysermc.configurate")
}

dependencies {
    paperweight.paperDevBundle("26.4.1.build.+")

    compileOnly("org.jetbrains:annotations:26.1.0")
    compileOnly("org.projectlombok:lombok:1.18.46")
    annotationProcessor("org.projectlombok:lombok:1.18.46")

    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("com.mysql:mysql-connector-j:9.7.0")
    implementation("com.h2database:h2:2.4.240")
    implementation("org.spongepowered:configurate-yaml:4.2.0")
    implementation("com.squareup.okhttp3:okhttp:5.4.0")
    implementation("com.google.code.gson:gson:2.14.0")
    // brigadier 由服务端提供（26.4 平台自带 1.3.11），仅编译期引用，避免与平台实现冲突
    compileOnly("com.mojang:brigadier:1.3.11")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

tasks {
    shadowJar {
        archiveBaseName = "RSLB"

        mergeServiceFiles()

        val relocate = listOf(
            "com.zaxxer.hikari" to "com.rserene.chosen.server.libs.hikari",
            "com.mysql" to "com.rserene.chosen.server.libs.mysql",
            "org.h2" to "com.rserene.chosen.server.libs.h2",
            "org.spongepowered.configurate" to "com.rserene.chosen.server.libs.configurate",
            "okhttp3" to "com.rserene.chosen.server.libs.okhttp",
            "okio" to "com.rserene.chosen.server.libs.okio",
            "org.objectweb.asm" to "com.rserene.chosen.server.libs.asm",
            "com.google.gson" to "com.rserene.chosen.server.libs.gson"
        )
        relocate.forEach { (from, to) -> relocate(from, to) }

        exclude("META-INF/maven/**")
        exclude("META-INF/versions/**")
        exclude("module-info.class")
        exclude("META-INF/*.kotlin_module")
        exclude("META-INF/kotlin-stdlib.kotlin_module")
        exclude("META-INF/okhttp3.kotlin_module")
    }

    build {
        dependsOn(shadowJar)
    }

    runServer {
        minecraftVersion("26.4.1")
        jvmArgs("-Xms2G", "-Xmx2G")
    }

    processResources {
        val props = mapOf("version" to version)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }
}
