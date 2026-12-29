plugins {
    java
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.mirukusora26"
version = "0.0.1-SNAPSHOT"
description = "SOJ"

// GHSA-hjgg-fgrg-v37h 수정 버전이 Spring Boot BOM에 반영될 때까지 사용한다.
extra["tomcat.version"] = "11.0.30"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
    providers.gradleProperty("sbeStarterRepository").orNull?.let { location ->
        exclusiveContent {
            forRepository {
                maven {
                    name = "sbeStarter"
                    url = uri(location)
                }
            }
            filter { includeModule("com.mirukusora26.sbe", "sbe-spring-boot-starter") }
        }
    }
}

dependencies {
    implementation("com.mirukusora26.sbe:sbe-spring-boot-starter:0.3.0")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    developmentOnly("org.springframework.boot:spring-boot-docker-compose")
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-api:3.2.1")
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// 학습은 운영자가 지정한 SOJ 데이터베이스에서만 별도 프로세스로 실행한다.
springBoot {
    mainClass.set("com.mirukusora26.soj.SojApplication")
}

tasks.register<JavaExec>("trainRecommendations") {
    group = "application"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.mirukusora26.soj.recommendation.RecommendationTrainer")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
}
