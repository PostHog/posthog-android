@file:Suppress("ktlint:standard:max-line-length")

version = properties["springBootStarterVersion"].toString()

plugins {
    `java-library`

    // publish
    `maven-publish`
    signing
}

// Spring Boot 3 and 4 both require Java 17.
java {
    withSourcesJar()
    withJavadocJar()
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// Keeps a newer JDK from compiling calls to methods that Java 17 doesn't have.
tasks.named<JavaCompile>("compileJava") {
    options.release.set(17)
}

// Compiled against the oldest supported Spring Boot, and tested on that and on the newest one.
val springBoot3Version = PosthogBuildConfig.Dependencies.SPRING_BOOT_3
val springBoot4Version = PosthogBuildConfig.Dependencies.SPRING_BOOT_4

dependencies {
    api(project(":posthog-server"))
    implementation("com.google.code.gson:gson:${PosthogBuildConfig.Dependencies.GSON}")

    // The app brings Spring itself, so its version stays the app's choice and off the published POM.
    compileOnly(platform("org.springframework.boot:spring-boot-dependencies:$springBoot3Version"))
    compileOnly("org.springframework.boot:spring-boot-autoconfigure")
    compileOnly("org.springframework:spring-webmvc")
    compileOnly("org.springframework:spring-webflux")
    compileOnly("jakarta.servlet:jakarta.servlet-api")
    annotationProcessor("org.springframework.boot:spring-boot-configuration-processor:$springBoot3Version")

    testImplementation(platform("org.springframework.boot:spring-boot-dependencies:$springBoot3Version"))
    testImplementation("org.springframework.boot:spring-boot-starter-web")
    testImplementation("org.springframework.boot:spring-boot-starter-webflux")
    testImplementation("junit:junit:4.13.2")
}

// The same compiled classes and tests, with Spring Boot 4 on the classpath.
val springBoot4TestRuntime by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
    }
}

dependencies {
    springBoot4TestRuntime(project(":posthog-server"))
    springBoot4TestRuntime("com.google.code.gson:gson:${PosthogBuildConfig.Dependencies.GSON}")
    springBoot4TestRuntime(platform("org.springframework.boot:spring-boot-dependencies:$springBoot4Version"))
    springBoot4TestRuntime("org.springframework.boot:spring-boot-starter-webmvc")
    springBoot4TestRuntime("org.springframework.boot:spring-boot-starter-webflux")
    springBoot4TestRuntime("junit:junit:4.13.2")
}

val testSpringBoot4 by tasks.registering(Test::class) {
    description = "Runs the tests on Spring Boot $springBoot4Version."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().output + sourceSets.main.get().output + springBoot4TestRuntime
    systemProperty("posthog.expectedSpringBoot", springBoot4Version)
}

tasks.named<Test>("test") {
    systemProperty("posthog.expectedSpringBoot", springBoot3Version)
}

tasks.check {
    dependsOn(testSpringBoot4)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])

            postHogConfig(project.name, project.version.toString())
            pom.postHogConfig(
                project.name,
                moduleDescription = "Official PostHog starter for Spring Boot: error tracking for web requests, @Async, @Scheduled and startup",
            )
        }
    }
    signing.postHogConfig("maven", this)
}

tasks.javadoc {
    (options as StandardJavadocDocletOptions).addBooleanOption("html5", true)
}
