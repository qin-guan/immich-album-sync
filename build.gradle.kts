plugins {
    kotlin("jvm") version "2.2.21"
    id("org.springframework.boot") version "3.5.12"
}

repositories { mavenCentral() }

kotlin { jvmToolchain(21) }

dependencies {
    implementation(platform("org.jetbrains.kotlin:kotlin-bom:2.2.21"))
    implementation(platform("org.springframework.boot:spring-boot-dependencies:3.5.12"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework:spring-web")
    implementation("org.reactivestreams:reactive-streams") // MultipartBodyBuilder signatures
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation(kotlin("reflect"))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }
