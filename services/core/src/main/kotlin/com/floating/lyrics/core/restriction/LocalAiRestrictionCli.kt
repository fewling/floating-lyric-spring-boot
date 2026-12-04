package com.floating.lyrics.core.restriction

import com.floating.lyrics.core.config.RuntimeConfigArtifactReader
import java.nio.file.Path
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import kotlin.system.exitProcess
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** Explicit synthetic operator process; never an authenticated production control. */
object LocalAiRestrictionCli {
    @JvmStatic
    fun main(arguments: Array<String>) {
        val output = JsonMapper.builder().build().createObjectNode()
            .put("synthetic", true).put("cloudDurabilityProven", false)
            .put("paidWorkAuthorized", false).put("authorization", "NONE_LOCAL_REHEARSAL")
        val code = try {
            val command = arguments.firstOrNull() ?: throw LocalRestrictionCommandException()
            if (command !in setOf("initialize-synthetic", "disable-ai", "disable-model", "status",
                    "reconcile", "clear-for-baseline")) throw LocalRestrictionCommandException()
            val disabling = command == "disable-ai" || command == "disable-model"
            val clearing = command == "clear-for-baseline"
            val baselineSelected = command == "reconcile" || clearing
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
                (if (disabling || clearing) setOf("--operation-id", "--reason") else emptySet()) +
                (if (command == "disable-model") setOf("--provider", "--family",
                    if (options.containsKey("--model-id-base64")) "--model-id-base64" else "--model-id") else emptySet()) +
                (if (baselineSelected) setOf("--baseline-artifact", "--baseline-artifact-sha256",
                    "--baseline-schema-sha256", "--baseline-source-commit") else emptySet()) +
                (if (clearing) setOf("--proof", "--disable-operation-id", "--expected-state-sha256") else emptySet())
            if (options.keys != required) throw LocalRestrictionCommandException()
            val state = Path.of(options.getValue("--state-directory"))
            val journal = Path.of(options.getValue("--journal-directory"))
            if (!state.isAbsolute || !journal.isAbsolute) throw LocalRestrictionCommandException()
            if (disabling || clearing) {
                LocalRestrictionFormat.validateCommand(options.getValue("--operation-id"), options.getValue("--reason"))
            }
            if (clearing) {
                LocalRestrictionFormat.validateCommand(options.getValue("--disable-operation-id"), options.getValue("--proof"))
                if (!Regex("[0-9a-f]{64}").matches(options.getValue("--expected-state-sha256"))) {
                    throw LocalRestrictionCommandException()
                }
            }
            val model = if (command == "disable-model") LocalModelTarget(options.getValue("--provider"),
                options.getValue("--family"), modelId(options)) else null
            val baseline = if (baselineSelected) {
                val expected = LocalBaselineIdentity(options.getValue("--baseline-artifact-sha256"),
                    options.getValue("--baseline-schema-sha256"), options.getValue("--baseline-source-commit"))
                val artifact = try {
                    Path.of(options.getValue("--baseline-artifact"))
                } catch (exception: Exception) {
                    throw LocalRestrictionCommandException()
                }
                if (!artifact.isAbsolute) throw LocalRestrictionCommandException()
                val selected = RuntimeConfigArtifactReader.read(artifact.toString(), expected.artifactSha256, expected.schemaSha256)
                if (selected.baselineIdentity != expected) throw LocalRestrictionUnavailableException()
                expected
            } else null
            val store = LocalAiRestrictionStore(state, journal)
            when (command) {
                "initialize-synthetic", "status" -> {
                    val status = if (command == "initialize-synthetic") store.initializeSynthetic() else store.status()
                    output.put("outcome", if (command == "initialize-synthetic") "INITIALIZED_SYNTHETIC" else "STATUS_LOCAL")
                    putStatus(output, status)
                    0
                }
                "reconcile" -> {
                    val result = store.reconcile(checkNotNull(baseline))
                    output.put("outcome", "RECONCILED_LOCAL")
                    putStatus(output, result.status)
                    output.put("stateSha256", result.stateSha256)
                    putBaseline(output, baseline)
                    0
                }
                else -> {
                    val result = if (clearing) store.clearForBaseline(
                        operationId = options.getValue("--operation-id"),
                        reason = options.getValue("--reason"),
                        change = LocalBaselineClearChange(
                            disableOperationId = options.getValue("--disable-operation-id"),
                            expectedStateSha256 = options.getValue("--expected-state-sha256"),
                            baseline = checkNotNull(baseline),
                            proofCode = options.getValue("--proof"),
                        ))
                        else if (model == null) store.disableAi(options.getValue("--operation-id"), options.getValue("--reason"))
                        else store.disableModel(options.getValue("--operation-id"), options.getValue("--reason"), model)
                    output.put("outcome", if (result.confirmed) "CONFIRMED_LOCAL" else "UNCONFIRMED")
                    if (clearing) {
                        output.put("action", "CLEAR_FOR_BASELINE")
                            .put("operationId", result.operationId).put("recordedAt", result.recordedAt)
                            .put("disableOperationId", options.getValue("--disable-operation-id"))
                        putBaseline(output, checkNotNull(baseline))
                    } else {
                        output.put("restricted", true).put("operationId", result.operationId).put("recordedAt", result.recordedAt)
                    }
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

    private fun putStatus(output: ObjectNode, status: LocalRestrictionStatus) {
        output.put("restricted", status.restricted)
            .put("confirmedOperationCount", status.confirmedOperationCount)
            .put("unconfirmedOperationCount", status.unconfirmedOperationCount)
            .put("globalAiRestricted", status.globalAiRestricted)
            .put("modelRestrictionCount", status.modelTargets.size)
    }

    private fun putBaseline(output: ObjectNode, baseline: LocalBaselineIdentity) {
        output.putObject("baseline").put("artifactSha256", baseline.artifactSha256)
            .put("schemaSha256", baseline.schemaSha256).put("sourceCommit", baseline.sourceCommit)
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
