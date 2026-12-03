package com.floating.lyrics.core.restriction

import java.nio.file.Path
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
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
            if (command !in setOf("initialize-synthetic", "disable-ai", "disable-model", "status")) throw LocalRestrictionCommandException()
            val disabling = command == "disable-ai" || command == "disable-model"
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
                (if (disabling) setOf("--operation-id", "--reason") else emptySet()) +
                (if (command == "disable-model") setOf("--provider", "--family",
                    if (options.containsKey("--model-id-base64")) "--model-id-base64" else "--model-id") else emptySet())
            if (options.keys != required) throw LocalRestrictionCommandException()
            val state = Path.of(options.getValue("--state-directory"))
            val journal = Path.of(options.getValue("--journal-directory"))
            if (!state.isAbsolute || !journal.isAbsolute) throw LocalRestrictionCommandException()
            if (disabling) {
                LocalRestrictionFormat.validateCommand(options.getValue("--operation-id"), options.getValue("--reason"))
            }
            val model = if (command == "disable-model") LocalModelTarget(options.getValue("--provider"),
                options.getValue("--family"), modelId(options)) else null
            val store = LocalAiRestrictionStore(state, journal)
            when (command) {
                "initialize-synthetic", "status" -> {
                    val status = if (command == "initialize-synthetic") store.initializeSynthetic() else store.status()
                    output.put("outcome", if (command == "initialize-synthetic") "INITIALIZED_SYNTHETIC" else "STATUS_LOCAL")
                    output.put("restricted", status.restricted)
                    output.put("confirmedOperationCount", status.confirmedOperationCount)
                    output.put("unconfirmedOperationCount", status.unconfirmedOperationCount)
                    output.put("globalAiRestricted", status.globalAiRestricted)
                    output.put("modelRestrictionCount", status.modelTargets.size)
                    0
                }
                else -> {
                    val result = if (model == null) store.disableAi(options.getValue("--operation-id"), options.getValue("--reason"))
                        else store.disableModel(options.getValue("--operation-id"), options.getValue("--reason"), model)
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

    private fun modelId(options: Map<String, String>): String {
        val encoded = options["--model-id-base64"] ?: return options.getValue("--model-id")
        return try {
            if (encoded.length > 4 * ((1_024 + 2) / 3)) throw LocalRestrictionCommandException()
            val bytes = Base64.getDecoder().decode(encoded)
            if (bytes.size > 1_024 || Base64.getEncoder().encodeToString(bytes) != encoded) throw LocalRestrictionCommandException()
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (exception: Exception) {
            throw LocalRestrictionCommandException()
        }
    }
}
