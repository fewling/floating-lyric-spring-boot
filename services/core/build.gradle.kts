import java.nio.file.Path as NioPath

plugins {
	id("floating-lyric.spring-service")
}

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-web")
	implementation("com.amazonaws.serverless:aws-serverless-java-container-springboot4:3.0.5")
	// #335 shared-store adapter: exact candidate, with one small synchronous JDK
	// transport. No default async/Apache client or unrelated dependency upgrade.
	implementation("software.amazon.awssdk:dynamodb:2.59.16") {
		exclude(group = "software.amazon.awssdk", module = "apache-client")
		exclude(group = "software.amazon.awssdk", module = "apache5-client")
		exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
	}
	implementation("software.amazon.awssdk:url-connection-client:2.59.16")
}

dependencyLocking {
	lockAllConfigurations()
}

// Private provider wire models are generated from their independent source
// contract. This does not add the ingress schema to Android's public client.
sourceSets.named("main") {
	java.srcDir("src/generated/java")
}

// The opt-in synthetic operator command has a separate main. Keep the existing
// HTTP/Boot entrypoint explicit instead of relying on single-main inference.
springBoot {
	mainClass = "com.floating.lyrics.core.CoreApplicationKt"
}

// The local database integration suite is explicit and fails its prerequisites
// rather than silently skipping. Ordinary tests need no external local runtime.
tasks.named<Test>("test") {
	useJUnitPlatform { excludeTags("local-dynamodb") }
	systemProperty("local.restriction.cli.classpath", sourceSets.test.get().runtimeClasspath.asPath)
}

val localDynamoDistribution = providers.gradleProperty("localDynamoDistribution")
val compileLocalDynamoLauncher by tasks.registering(JavaCompile::class) {
	group = "verification"
	description = "Compile the pinned loopback-only local DynamoDB test launcher."
	source(rootProject.file("scripts/local-dynamodb/LoopbackDynamoDBLocal.java"))
	classpath = files(localDynamoDistribution.map { directory ->
		val distribution = NioPath.of(directory)
		require(distribution.isAbsolute) { "Local DynamoDB distribution must be absolute." }
		listOf(distribution.resolve("DynamoDBLocal.jar").toFile(), fileTree(distribution.resolve("DynamoDBLocal_lib").toFile()) { include("*.jar") })
	})
	options.encoding = "UTF-8"
	options.compilerArgs.add("-proc:none")
	destinationDirectory.set(layout.buildDirectory.dir("local-dynamodb-launcher"))
	doFirst {
		require(localDynamoDistribution.isPresent) { "Explicit -PlocalDynamoDistribution is required." }
		require(NioPath.of(localDynamoDistribution.get()).isAbsolute) { "Local DynamoDB distribution must be absolute." }
	}
}

tasks.register<Test>("localSupportersStoreTest") {
	group = "verification"
	description = "Exercise the shared supporter inbox/projection using real owned local DynamoDB."
	doNotTrackState("Each explicit invocation must validate runtime arguments and exercise a fresh owned database.")
	testClassesDirs = sourceSets.test.get().output.classesDirs
	classpath = sourceSets.test.get().runtimeClasspath
	// Keep one operator classpath per executor: duplicating the entire resolved
	// path in JVM system properties exceeds the Windows process command limit.
	systemProperty("local.supporter.cli.classpath", sourceSets.test.get().runtimeClasspath.asPath)
	providers.gradleProperty("localConfigReleaseInputs").orNull
		?.let { systemProperty("local.config.release.inputs", it) }
	dependsOn(tasks.named("testClasses"), compileLocalDynamoLauncher)
	useJUnitPlatform { includeTags("local-dynamodb") }
	doFirst {
		val distribution = localDynamoDistribution.orNull
			?: throw GradleException("Explicit -PlocalDynamoDistribution is required.")
		val artifacts = providers.gradleProperty("localDynamoArtifacts").orNull
			?: throw GradleException("Explicit -PlocalDynamoArtifacts is required.")
		require(NioPath.of(distribution).isAbsolute && NioPath.of(artifacts).isAbsolute) { "Local runtime/artifact roots must be absolute." }
		systemProperty("local.dynamodb.distribution", file(distribution).absolutePath)
		systemProperty("local.dynamodb.artifacts", file(artifacts).absolutePath)
		systemProperty("local.dynamodb.launcher.classes", compileLocalDynamoLauncher.get().destinationDirectory.get().asFile.absolutePath)
	}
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
