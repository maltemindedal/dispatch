plugins {
    java
    alias(libs.plugins.spring.boot)
}

description = "Spring Boot REST API in front of the queue engine."

dependencies {
    // Boot's dependency versions, applied as a plain Gradle platform. Constraints only raise a
    // version, so a version the catalog or another module asks for still wins when it is higher.
    implementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))

    // Keep Jackson on the newer minor. The Boot platform supplies all embedded Tomcat versions.
    implementation(platform(rootProject.libs.jackson.bom))

    implementation(project(":dispatch-core"))
    implementation(project(":dispatch-postgres"))

    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-validation")

    runtimeOnly(rootProject.libs.postgresql)
    runtimeOnly(rootProject.libs.h2)
    // Boot 4 moved the H2 console out of the core auto-configuration into its own module.
    runtimeOnly("org.springframework.boot:spring-boot-h2console")

    testImplementation(testFixtures(project(":dispatch-core")))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // Boot 4 split the web test support out of spring-boot-starter-test: MockMvc's auto-configuration
    // and RestTestClient's each have their own module now.
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
    testImplementation(rootProject.libs.testcontainers.junit)
    testImplementation(rootProject.libs.testcontainers.postgresql)
}

tasks.test {
    // ConfigurationDocTableTest reads this table even when no Java or YAML changed.
    inputs.file(rootProject.file("docs/reference/configuration.md"))
        .withPropertyName("configurationDoc")
}
