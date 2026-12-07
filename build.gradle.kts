import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
    id("org.jetbrains.changelog")
}

tasks.runIde {
    jvmArgs("-Dfile.encoding=UTF-8")
    jvmArgs("-Dconsole.encoding=UTF-8")
}

tasks.test {
    jvmArgs("-Xshare:off") // 关闭 CDS，避免与自定义 ClassLoader 冲突时输出 JVM 警告
    jvmArgs("-Dfile.encoding=UTF-8")
    jvmArgs("-Dconsole.encoding=UTF-8")
    systemProperty(
        "java.util.logging.config.file",
        layout.projectDirectory.file("test-logging.properties").asFile.absolutePath
    )
}

dependencies {
    testImplementation("junit:junit:4.13.2")

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        intellijIdea("2026.1.1")
        bundledPlugin("com.intellij.java")

        testFramework(TestFrameworkType.Platform)
    }
}
