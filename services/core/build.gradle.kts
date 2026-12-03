plugins {
	id("floating-lyric.spring-service")
}

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-web")
	implementation("com.amazonaws.serverless:aws-serverless-java-container-springboot4:3.0.5")
}

dependencyLocking {
	lockAllConfigurations()
}

// The opt-in synthetic operator command has a separate main. Keep the existing
// HTTP/Boot entrypoint explicit instead of relying on single-main inference.
springBoot {
	mainClass = "com.floating.lyrics.core.CoreApplicationKt"
}

tasks.withType<Test>().configureEach {
	systemProperty("local.restriction.cli.classpath", sourceSets.test.get().runtimeClasspath.asPath)
}

tasks.withType<AbstractArchiveTask>().configureEach {
	isPreserveFileTimestamps = false
	isReproducibleFileOrder = true
}

// Lambda's Java runtime loads application and dependency JARs from lib/.
// Keep the ordinary Boot executable JAR for the local HTTP entry point.
tasks.register<Zip>("lambdaZip") {
	group = "build"
	description = "Package the core handler and runtime dependencies without deploying them."
	archiveFileName = "core-local-lambda.zip"
	destinationDirectory = layout.buildDirectory.dir("distributions")
	duplicatesStrategy = DuplicatesStrategy.FAIL
	into("lib") {
		from(tasks.named<Jar>("jar"))
		from(configurations.runtimeClasspath)
	}
}
