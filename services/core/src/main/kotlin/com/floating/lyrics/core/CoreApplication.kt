package com.floating.lyrics.core

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

// The Lambda adapter supplies its own servlet factory during event invocation.
// Its transitive Spring Cloud no-op server would otherwise replace Tomcat even
// for an ordinary local HTTP launch (and reports port 0 without listening).
@SpringBootApplication(
    excludeName = ["org.springframework.cloud.function.serverless.web.ServerlessAutoConfiguration"],
)
class CoreApplication

fun main(args: Array<String>) {
	runApplication<CoreApplication>(*args)
}
