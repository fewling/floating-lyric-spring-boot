plugins {
	id("floating-lyric.kotlin-library")
}

dependencies {
	implementation(project(":libs:identity-protection"))
	implementation("com.amazonaws:aws-lambda-java-core:1.4.0") {
		version { strictly("1.4.0") }
	}
	implementation("tools.jackson.core:jackson-databind:3.1.4") {
		version { strictly("3.1.4") }
	}
	implementation("tools.jackson.core:jackson-core:3.1.4") {
		version { strictly("3.1.4") }
	}
	implementation("com.fasterxml.jackson.core:jackson-annotations:2.21") {
		version { strictly("2.21") }
	}
}

dependencyLocking {
	lockAllConfigurations()
}
