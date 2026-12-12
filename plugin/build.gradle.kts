import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import java.io.InputStream
import java.security.MessageDigest
import java.util.jar.JarInputStream
import java.util.zip.ZipFile
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.bundling.Zip
import org.gradle.jvm.tasks.Jar
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.2.10"
    id("org.jetbrains.intellij.platform") version "2.7.2"
    id("com.gradleup.shadow") version "8.3.6" apply false
}

group = "com.lhstack"
version = "1.1.6.2"
evaluationDependsOn(":sdk")
repositories {
    intellijPlatform {
        defaultRepositories()
    }
    mavenLocal()
    mavenCentral()
}

configurations.configureEach {
    exclude(group = "org.slf4j", module = "slf4j-api")
    exclude(group = "org.slf4j", module = "slf4j-simple")
    exclude(group = "org.slf4j", module = "slf4j-nop")
    exclude(group = "org.slf4j", module = "slf4j-log4j12")
    exclude(group = "org.slf4j", module = "slf4j-reload4j")
}

intellijPlatform {
    // This plugin has no applicationConfigurable/projectConfigurable extensions.
    // Running traverseUI generates no plugin-owned settings index and may collide with
    // an active runIde instance that uses the same sandbox.
    buildSearchableOptions.set(false)
}

val svgRenderer by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
// IDE 也会捆绑 JSVG；编译、测试和发布统一使用独立命名空间的这一份。
val svgRendererJar by tasks.registering(ShadowJar::class) {
    configurations = listOf(svgRenderer)
    archiveBaseName.set("jtools-svg-renderer")
    archiveClassifier.set("")
    relocate("com.github.weisj.jsvg", "com.lhstack.tools.vendor.jsvg")
}

dependencies {
    svgRenderer("com.github.weisj:jsvg:2.2.0")
    implementation(files(svgRendererJar.flatMap { it.archiveFile }))
    // https://mvnrepository.com/artifact/cn.hutool/hutool-core
    implementation("cn.hutool:hutool-core:5.8.37")
    // sqlite + mybatis-plus + hikaricp (persistence)
    implementation("org.xerial:sqlite-jdbc:3.50.3.0")
    implementation("com.zaxxer:HikariCP:4.0.3")
    implementation("com.baomidou:mybatis-plus:3.5.3.1")
    implementation("org.springframework:spring-core:5.3.39")
    implementation("org.springframework:spring-jdbc:5.3.39")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.19.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("dnsjava:dnsjava:3.6.5")
    implementation("org.jsoup:jsoup:1.22.2")
    implementation("org.htmlunit:htmlunit:4.21.0")
    implementation("io.modelcontextprotocol.sdk:mcp:1.1.3")
    implementation("org.commonmark:commonmark:0.28.0")
    implementation("org.commonmark:commonmark-ext-autolink:0.28.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.28.0")
    implementation("org.commonmark:commonmark-ext-task-list-items:0.28.0")
    implementation(project(":sdk"))
    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.12.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("junit:junit:4.13.2")
    intellijPlatform{
        val localPlatform = providers.gradleProperty("intellijPlatformLocalPath").orNull
        if (localPlatform != null) local(localPlatform)
        else intellijIdeaCommunity("2025.1")
        bundledPlugin("com.intellij.java")
        bundledPlugin("com.intellij.gradle")
        bundledPlugin("org.jetbrains.idea.maven")
        bundledPlugin("org.jetbrains.idea.gradle.dsl")
    }

}
val sdkProject = project(":sdk")
val sdkVersion = sdkProject.version.toString()
val instrumentedJar = tasks.named<Jar>("instrumentedJar")
val sdkComposedJar = sdkProject.tasks.named<Jar>("composedJar")

tasks {
    // Set the JVM compatibility versions
    withType<Copy> {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
    withType<Jar> {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
    withType<Zip> {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
    withType<JavaCompile> {
        sourceCompatibility = "17"
        targetCompatibility = "17"
        options.encoding = "UTF-8"
    }
    withType<Test> {
        useJUnitPlatform()
    }
    withType<JavaExec> {
        jvmArgs("-Dfile.encoding=UTF-8")
    }

    withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
        compilerOptions{
            jvmTarget.set(JvmTarget.JVM_17)
            freeCompilerArgs = listOf("-Xjvm-default=all")
        }
    }

    patchPluginXml {
        sinceBuild.set("251.0")
        untilBuild.set("263.*")
    }

    signPlugin {
        certificateChain.set(System.getenv("CERTIFICATE_CHAIN"))
        privateKey.set(System.getenv("PRIVATE_KEY"))
        password.set(System.getenv("PRIVATE_KEY_PASSWORD"))
    }

    publishPlugin {
        token.set(System.getenv("PUBLISH_TOKEN"))
    }

    named<Zip>("buildPlugin") {
        doLast {
            fun classes(input: InputStream): Map<String, List<Byte>> =
                JarInputStream(input).use { jar ->
                    buildMap {
                        while (true) {
                            val entry = jar.nextJarEntry ?: break
                            if (!entry.isDirectory && entry.name.endsWith(".class")) {
                                put(entry.name, MessageDigest.getInstance("SHA-256").digest(jar.readBytes()).toList())
                            }
                        }
                    }
                }
            ZipFile(archiveFile.get().asFile).use { zip ->
                val jars = zip.entries().asSequence().filter { it.name.endsWith(".jar") }.toList()
                val renderer = svgRendererJar.get().archiveFile.get().asFile
                val rendererEntry = jars.single { it.name.endsWith("/lib/${renderer.name}") }
                val rendererClasses = classes(zip.getInputStream(rendererEntry))
                check("com/lhstack/tools/vendor/jsvg/parser/SVGLoader.class" in rendererClasses &&
                    rendererClasses.keys.none { it.startsWith("com/github/weisj/jsvg/") } &&
                    rendererClasses == classes(renderer.inputStream())
                ) { "发布 ZIP 未包含正确重定位的 SVG 渲染库" }
                listOf(
                    "${project.name}-${project.version}.jar" to instrumentedJar.get().archiveFile.get().asFile,
                    "sdk-$sdkVersion.jar" to sdkComposedJar.get().archiveFile.get().asFile
                ).forEach { (name, expected) ->
                    val entry = jars.single { it.name.endsWith("/lib/$name") }
                    val expectedClasses = classes(expected.inputStream())
                    check(expectedClasses.isNotEmpty() && classes(zip.getInputStream(entry)) == expectedClasses) {
                        "发布 ZIP 中的 $name 与已验证产物不一致"
                    }
                }
            }
        }
    }
}
