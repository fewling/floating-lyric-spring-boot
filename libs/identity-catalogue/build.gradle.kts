plugins {
	id("floating-lyric.kotlin-library")
	application
}

dependencies {
	implementation(project(":libs:identity-protection"))
	// Reuse the exact, already selected backend Jackson 3 profile. No YAML engine,
	// AWS SDK, database adapter or authority/publication implementation is added.
	implementation("tools.jackson.core:jackson-databind") {
		version { strictly("3.1.4") }
	}
	implementation("tools.jackson.core:jackson-core") {
		version { strictly("3.1.4") }
	}
	implementation("com.fasterxml.jackson.core:jackson-annotations") {
		version { strictly("2.21") }
	}
	compileOnly("org.jspecify:jspecify") {
		version { strictly("1.0.0") }
	}
	compileOnly("jakarta.annotation:jakarta.annotation-api") {
		version { strictly("3.0.0") }
	}
}

dependencyLocking {
	lockAllConfigurations()
}

sourceSets.named("main") {
	java.srcDir("src/generated/java")
}

application {
	mainClass = "com.floating.lyrics.identity.catalogue.IdentityCatalogueOperatorKt"
}

kotlin {
	compilerOptions {
		allWarningsAsErrors.set(true)
	}
}

tasks.withType<JavaCompile>().configureEach {
	options.encoding = "UTF-8"
	options.compilerArgs.addAll(listOf("-proc:none", "-Xlint:all", "-Werror"))
}

tasks.withType<AbstractArchiveTask>().configureEach {
	isPreserveFileTimestamps = false
	isReproducibleFileOrder = true
}
