package com.floating.lyrics.core.restriction

import java.nio.file.Path
import kotlin.system.exitProcess
import tools.jackson.databind.json.JsonMapper

/** Explicit synthetic operator process; never an authenticated production control. */
object LocalAiRestrictionCli {
    @JvmStatic
    fun main(arguments: Array<String>) {
        val output = JsonMapper.builder().build().createObjectNode()
            .put("synthetic", true).put("cloudDurabilityProven", false)
            .put("paidWorkAuthorized", false).put("authorization", "NONE_LOCAL_REHEARSAL")
        val code = try {
            val command = arguments.firstOrNull() ?: throw LocalRestrictionCommandException()
            if (command !in setOf("initialize-synthetic", "disable-ai", "status")) throw LocalRestrictionCommandException()
            val options = linkedMapOf<String, String>()
            var index = 1
            while (index < arguments.size) {
                val option = arguments[index++]
                val value = if (option == "--synthetic-local-only") "true" else {
                    if (index >= arguments.size) throw LocalRestrictionCommandException()
                    arguments[index++]
                }
                if (options.putIfAbsent(option, value) != null) throw LocalRestrictionCommandException()
            }
            val required = setOf("--synthetic-local-only", "--state-directory", "--journal-directory") +
                if (command == "disable-ai") setOf("--operation-id", "--reason") else emptySet()
            if (options.keys != required) throw LocalRestrictionCommandException()
            val state = Path.of(options.getValue("--state-directory"))
            val journal = Path.of(options.getValue("--journal-directory"))
            if (!state.isAbsolute || !journal.isAbsolute) throw LocalRestrictionCommandException()
            if (command == "disable-ai") {
                LocalRestrictionFormat.validateCommand(options.getValue("--operation-id"), options.getValue("--reason"))
            }
            val store = LocalAiRestrictionStore(state, journal)
            when (command) {
                "initialize-synthetic", "status" -> {
                    val status = if (command == "initialize-synthetic") store.initializeSynthetic() else store.status()
                    output.put("outcome", if (command == "initialize-synthetic") "INITIALIZED_SYNTHETIC" else "STATUS_LOCAL")
                    output.put("restricted", status.restricted)
                    output.put("confirmedOperationCount", status.confirmedOperationCount)
                    output.put("unconfirmedOperationCount", status.unconfirmedOperationCount)
                    0
                }
                else -> {
                    val result = store.disableAi(options.getValue("--operation-id"), options.getValue("--reason"))
                    output.put("outcome", if (result.confirmed) "CONFIRMED_LOCAL" else "UNCONFIRMED")
                        .put("restricted", true).put("operationId", result.operationId).put("recordedAt", result.recordedAt)
                    result.receiptSha256?.let { digest ->
                        output.putObject("journalReceipt").put("versionId", digest).put("sha256", digest)
                    }
                    if (result.confirmed) 0 else 2
                }
            }
        } catch (exception: LocalRestrictionCommandException) {
            output.put("outcome", "INVALID_COMMAND")
            64
        } catch (exception: LocalRestrictionConflictException) {
            output.put("outcome", "OPERATION_CONFLICT")
            3
        } catch (exception: Exception) {
            output.put("outcome", "RESTRICTION_UNAVAILABLE")
            4
        }
        println(output.toString())
        exitProcess(code)
    }
}
