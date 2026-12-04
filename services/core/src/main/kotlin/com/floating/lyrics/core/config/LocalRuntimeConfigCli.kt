package com.floating.lyrics.core.config

import com.floating.lyrics.core.supporters.LocalSupporterDynamoClient
import kotlin.system.exitProcess

/** Explicit synthetic local activation; no default endpoint, provider or restriction authority. */
object LocalRuntimeConfigCli {
    @JvmStatic
    fun main(arguments: Array<String>) {
        val declaration = try {
            parse(arguments)
        } catch (_: LocalRuntimeConfigCommandException) {
            finish(64, "{\"outcome\":\"INVALID_COMMAND\"}")
        } catch (_: Exception) {
            finish(4, "{\"outcome\":\"RELEASE_UNAVAILABLE\"}")
        }
        when (val result = activate(declaration)) {
            is LocalRuntimeConfigActivationResult.Confirmed -> finish(0,
                "{\"outcome\":\"CONFIRMED\",\"operationId\":\"${result.operationId}\",\"generation\":${result.generation}," +
                    "\"activeGeneration\":${result.activeGeneration},\"replayed\":${result.replayed}}")
            LocalRuntimeConfigActivationResult.Unconfirmed -> finish(2, "{\"outcome\":\"UNCONFIRMED\"}")
            LocalRuntimeConfigActivationResult.Conflict -> finish(3, "{\"outcome\":\"OPERATION_CONFLICT\"}")
            LocalRuntimeConfigActivationResult.Unavailable -> finish(4, "{\"outcome\":\"RELEASE_UNAVAILABLE\"}")
        }
    }

    private fun activate(declaration: LocalRuntimeConfigDeclaration): LocalRuntimeConfigActivationResult {
        var adapter: DynamoLocalRuntimeConfigActivation? = null
        return try {
            declaration.verifyArtifact()
            val selected = DynamoLocalRuntimeConfigActivation(LocalSupporterDynamoClient.connect(declaration.endpoint))
            adapter = selected
            selected.use { it.activate(declaration) }
        } catch (_: Exception) {
            // A failed close after a possible write cannot turn the result into pre-write unavailability.
            if (adapter?.activationMayHaveOccurred == true) LocalRuntimeConfigActivationResult.Unconfirmed
            else LocalRuntimeConfigActivationResult.Unavailable
        }
    }

    private fun parse(arguments: Array<String>): LocalRuntimeConfigDeclaration {
        val options = linkedMapOf<String, String>()
        if (arguments.firstOrNull() != "activate") throw LocalRuntimeConfigCommandException()
        var index = 1
        while (index < arguments.size) {
            val key = arguments[index++]
            val value = when (key) {
                "--synthetic-local-only" -> "true"
                "--declaration-file" -> {
                    if (index >= arguments.size) throw LocalRuntimeConfigCommandException()
                    arguments[index++]
                }
                else -> throw LocalRuntimeConfigCommandException()
            }
            if (options.putIfAbsent(key, value) != null) throw LocalRuntimeConfigCommandException()
        }
        if (options.keys != setOf("--synthetic-local-only", "--declaration-file")) {
            throw LocalRuntimeConfigCommandException()
        }
        return LocalRuntimeConfigDeclaration.read(options.getValue("--declaration-file"))
    }

    private fun finish(code: Int, body: String): Nothing {
        System.out.write((body + "\n").toByteArray(Charsets.UTF_8))
        System.out.flush()
        exitProcess(code)
    }
}
