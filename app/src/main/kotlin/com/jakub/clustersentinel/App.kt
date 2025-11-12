package com.jakub.clustersentinel

import com.google.gson.GsonBuilder
import io.kubernetes.client.openapi.ApiClient
import io.kubernetes.client.openapi.Configuration
import io.kubernetes.client.openapi.apis.AppsV1Api
import io.kubernetes.client.openapi.apis.CoreV1Api
import io.kubernetes.client.openapi.apis.VersionApi
import io.kubernetes.client.openapi.models.V1Deployment
import io.kubernetes.client.openapi.models.V1Node
import io.kubernetes.client.openapi.models.V1NodeStatus
import io.kubernetes.client.openapi.models.V1NodeSystemInfo
import io.kubernetes.client.openapi.models.V1ContainerStatus
import io.kubernetes.client.openapi.models.V1PodCondition
import io.kubernetes.client.openapi.models.V1PodStatus
import io.kubernetes.client.openapi.models.VersionInfo
import io.kubernetes.client.util.Config
import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.default
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
fun main(args: Array<String>) {
    val parser = ArgParser("cluster-sentinel")
    val formatRaw by parser.option(
        ArgType.String,
        fullName = "format",
        shortName = "f",
        description = "Ausgabeformat (text | json)"
    ).default(OutputFormat.TEXT.wireName)
    val watch by parser.option(
        ArgType.Boolean,
        fullName = "watch",
        shortName = "w",
        description = "Watch-Modus für fortlaufendes Monitoring aktivieren"
    ).default(false)
    val intervalSecondsRaw by parser.option(
        ArgType.Int,
        fullName = "interval",
        shortName = "i",
        description = "Intervall für den Watch-Modus in Sekunden (>=5)"
    ).default(30)

    try {
        parser.parse(args)
    } catch (ex: Exception) {
        System.err.println("Argumente ungültig: ${ex.message}")
        exitProcess(64)
    }

    val format = try {
        OutputFormat.from(formatRaw)
    } catch (ex: IllegalArgumentException) {
        System.err.println(ex.message)
        exitProcess(64)
    }
    val intervalSeconds = intervalSecondsRaw.coerceAtLeast(5)

    val sentinel = try {
        ClusterSentinel.connect()
    } catch (ex: Exception) {
        System.err.println("Cluster Sentinel konnte nicht ausgeführt werden: ${ex.message}")
        exitProcess(1)
    }

    val runner = SentinelRunner(
        sentinel = sentinel,
        format = format,
        watch = watch,
        intervalSeconds = intervalSeconds
    )
    val exitCode = runner.run()
    exitProcess(exitCode)
}

class ClusterSentinel private constructor(
    private val core: CoreV1Api,
    private val apps: AppsV1Api,
    private val version: VersionApi
) {
    fun captureSnapshot(): ClusterSnapshot {
        val versionInfo = version.getCode().execute()
        val serverVersion = versionInfo.gitVersion
            ?: listOfNotNull(versionInfo.major, versionInfo.minor).joinToString(".").ifBlank { "unbekannt" }

        val nodes = core.listNode()
            .execute()
            .items
            ?.map { node ->
            NodeHealth(
                name = node.metadata?.name ?: "unbekannt",
                roles = extractRoles(node),
                ready = node.isReady(),
                kubeletVersion = node.status?.nodeInfo?.kubeletVersion ?: "unbekannt"
            )
            }
            .orEmpty()

        val namespaces = core.listNamespace()
            .execute()
            .items
            .orEmpty()

        val deployments = apps.listDeploymentForAllNamespaces()
            .execute()
            .items
            .orEmpty()
        val drifts = deployments.mapNotNull { deployment ->
            val spec = deployment.spec ?: return@mapNotNull null
            val status = deployment.status
            val desired = spec.replicas ?: 0
            val updated = status?.updatedReplicas ?: 0
            val available = status?.availableReplicas ?: 0
            val generation = deployment.metadata?.generation ?: 0L
            val observed = status?.observedGeneration ?: 0L
            val hasReplicaMismatch = desired != updated || desired != available
            val hasGenerationLag = observed < generation
            if (!hasReplicaMismatch && !hasGenerationLag) return@mapNotNull null
            DeploymentDrift(
                namespace = deployment.metadata?.namespace ?: "default",
                name = deployment.metadata?.name ?: "unbekannt",
                desired = desired,
                updated = updated,
                available = available,
                generation = generation,
                observedGeneration = observed
            )
        }

        val pods = core.listPodForAllNamespaces()
            .execute()
            .items
            .orEmpty()
        val namespaceWorkloads = pods
            .groupBy { pod -> pod.metadata?.namespace ?: "default" }
            .map { (namespace, namespacePods) ->
                NamespaceWorkload(
                    namespace = namespace,
                    totalPods = namespacePods.size,
                    runningPods = namespacePods.count { it.status?.phase.equals("Running", ignoreCase = true) },
                    pendingPods = namespacePods.count { it.status?.phase.equals("Pending", ignoreCase = true) },
                    failedPods = namespacePods.count { it.status?.phase.equals("Failed", ignoreCase = true) }
                )
            }
            .sortedByDescending { it.totalPods }

        return ClusterSnapshot(
            serverVersion = serverVersion,
            nodes = nodes,
            namespaceCount = namespaces.size,
            driftAlerts = drifts,
            totalDeployments = deployments.size,
            totalPods = pods.size,
            namespaceWorkloads = namespaceWorkloads
        )
    }

    companion object {
        private const val READ_TIMEOUT_SECONDS = 30L

        fun connect(): ClusterSentinel {
            val client = configureClient()
            relaxValidation()
            return ClusterSentinel(CoreV1Api(client), AppsV1Api(client), VersionApi(client))
        }

        private fun configureClient(): ApiClient {
            val client = try {
                Config.defaultClient()
            } catch (io: IOException) {
                throw IllegalStateException("Kubeconfig konnte nicht geladen werden (${io.message})", io)
            }
            client.httpClient = client.httpClient.newBuilder()
                .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
            Configuration.setDefaultApiClient(client)
            return client
        }

        private fun relaxValidation() {
            VersionInfo.openapiFields?.addAll(
                listOf(
                    "emulationMajor",
                    "emulationMinor",
                    "minCompatibilityMajor",
                    "minCompatibilityMinor"
                )
            )
            V1NodeStatus.openapiFields?.addAll(
                listOf(
                    "runtimeHandlers",
                    "features"
                )
            )
            V1NodeSystemInfo.openapiFields?.addAll(
                listOf(
                    "swap"
                )
            )
            V1PodStatus.openapiFields?.addAll(
                listOf(
                    "observedGeneration",
                    "hostIPs"
                )
            )
            V1PodCondition.openapiFields?.addAll(
                listOf(
                    "observedGeneration"
                )
            )
            V1ContainerStatus.openapiFields?.addAll(
                listOf(
                    "allocatedResources",
                    "resources",
                    "user",
                    "volumeMounts"
                )
            )
        }
    }
}

data class ClusterSnapshot(
    val serverVersion: String,
    val nodes: List<NodeHealth>,
    val namespaceCount: Int,
    val driftAlerts: List<DeploymentDrift>,
    val totalDeployments: Int,
    val totalPods: Int,
    val namespaceWorkloads: List<NamespaceWorkload>,
    val capturedAt: Instant = Instant.now()
)

data class NodeHealth(
    val name: String,
    val roles: List<String>,
    val ready: Boolean,
    val kubeletVersion: String
)

data class NamespaceWorkload(
    val namespace: String,
    val totalPods: Int,
    val runningPods: Int,
    val pendingPods: Int,
    val failedPods: Int
)

data class DeploymentDrift(
    val namespace: String,
    val name: String,
    val desired: Int,
    val updated: Int,
    val available: Int,
    val generation: Long,
    val observedGeneration: Long
) {
    val generationLag: Boolean
        get() = observedGeneration < generation
}

object ClusterReportFormatter {
    private val timestampFormatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
        .withLocale(Locale.GERMAN)
        .withZone(ZoneId.systemDefault())

    fun format(snapshot: ClusterSnapshot): String = buildString {
        appendLine("Cluster Sentinel – Status")
        appendLine("Erfasst: ${timestampFormatter.format(snapshot.capturedAt)}")
        appendLine("Kubernetes-Version: ${snapshot.serverVersion}")
        appendLine("Namespaces: ${snapshot.namespaceCount}")
        appendLine("Pods gesamt: ${snapshot.totalPods}")
        appendLine()
        appendLine("Knoten:")
        if (snapshot.nodes.isEmpty()) {
            appendLine("  • Keine Knoten gefunden.")
        } else {
            snapshot.nodes.forEach { node ->
                val roles = if (node.roles.isEmpty()) "roles=unbekannt" else node.roles.joinToString(", ")
                val status = if (node.ready) "Ready" else "Nicht bereit"
                appendLine("  • ${node.name} (${roles}) – $status, kubelet ${node.kubeletVersion}")
            }
        }
        appendLine()
        appendLine("Aktivste Namespaces (Top 5):")
        if (snapshot.namespaceWorkloads.isEmpty()) {
            appendLine("  • Keine Pods gefunden.")
        } else {
            snapshot.namespaceWorkloads.take(5).forEach { ns ->
                val statusSummary = buildList {
                    if (ns.runningPods > 0) add("${ns.runningPods} Running")
                    if (ns.pendingPods > 0) add("${ns.pendingPods} Pending")
                    if (ns.failedPods > 0) add("${ns.failedPods} Failed")
                }.ifEmpty { listOf("keine aktiven Stati") }
                appendLine("  • ${ns.namespace}: ${ns.totalPods} Pods (${statusSummary.joinToString(", ")})")
            }
        }
        appendLine()
        appendLine("Deployments mit Abweichungen:")
        if (snapshot.driftAlerts.isEmpty()) {
            appendLine("  • Keine Abweichungen festgestellt.")
        } else {
            snapshot.driftAlerts.forEach { drift ->
                val markers = buildList {
                    if (drift.desired != drift.updated) add("aktualisiert=${drift.updated}")
                    if (drift.desired != drift.available) add("verfügbar=${drift.available}")
                    if (drift.generationLag) add("Generation verzögert")
                }
                val markerText = markers.joinToString(", ").ifBlank { "keine Auffälligkeiten" }
                appendLine("  • ${drift.namespace}/${drift.name} → erwartet=${drift.desired} | $markerText")
            }
        }
        appendLine()
        appendLine("Gesamt geprüfte Deployments: ${snapshot.totalDeployments}")
    }
}

enum class OutputFormat(val wireName: String) {
    TEXT("text"),
    JSON("json");

    companion object {
        fun from(raw: String): OutputFormat =
            entries.firstOrNull { it.wireName.equals(raw, ignoreCase = true) }
                ?: throw IllegalArgumentException("Unbekanntes Ausgabeformat: $raw (erlaubt: text, json)")
    }
}

class SentinelRunner(
    private val sentinel: ClusterSentinel,
    private val format: OutputFormat,
    private val watch: Boolean,
    private val intervalSeconds: Int
) {
    fun run(): Int {
        while (true) {
            val snapshot = try {
                sentinel.captureSnapshot()
            } catch (ex: Exception) {
                System.err.println("Abfrage fehlgeschlagen: ${ex.message}")
                if (!watch) {
                    return 1
                }
                if (!waitForNextTick()) {
                    return 0
                }
                continue
            }

            when (format) {
                OutputFormat.TEXT -> println(ClusterReportFormatter.format(snapshot))
                OutputFormat.JSON -> println(ClusterSnapshotJsonEncoder.toJson(snapshot))
            }

            if (!watch) {
                return 0
            }

            if (format == OutputFormat.TEXT) {
                println("=".repeat(60))
            }

            if (!waitForNextTick()) {
                return 0
            }
        }
    }

    private fun waitForNextTick(): Boolean =
        try {
            Thread.sleep(intervalSeconds * 1000L)
            true
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
}

object ClusterSnapshotJsonEncoder {
    private val gson = GsonBuilder().setPrettyPrinting().create()

    fun toJson(snapshot: ClusterSnapshot): String {
        val payload = mapOf(
            "metadata" to mapOf(
                "capturedAt" to snapshot.capturedAt.toString(),
                "serverVersion" to snapshot.serverVersion
            ),
            "summary" to mapOf(
                "namespaceCount" to snapshot.namespaceCount,
                "totalDeployments" to snapshot.totalDeployments,
                "totalPods" to snapshot.totalPods
            ),
            "nodes" to snapshot.nodes.map { node ->
                mapOf(
                    "name" to node.name,
                    "roles" to node.roles,
                    "ready" to node.ready,
                    "kubeletVersion" to node.kubeletVersion
                )
            },
            "namespaceWorkloads" to snapshot.namespaceWorkloads.map { ns ->
                mapOf(
                    "namespace" to ns.namespace,
                    "totalPods" to ns.totalPods,
                    "runningPods" to ns.runningPods,
                    "pendingPods" to ns.pendingPods,
                    "failedPods" to ns.failedPods
                )
            },
            "driftAlerts" to snapshot.driftAlerts.map { drift ->
                mapOf(
                    "namespace" to drift.namespace,
                    "name" to drift.name,
                    "desired" to drift.desired,
                    "updated" to drift.updated,
                    "available" to drift.available,
                    "generation" to drift.generation,
                    "observedGeneration" to drift.observedGeneration,
                    "generationLag" to drift.generationLag
                )
            }
        )
        return gson.toJson(payload)
    }
}

private fun V1Node.isReady(): Boolean =
    this.status?.conditions.orEmpty().any { condition ->
        condition.type == "Ready" && condition.status.equals("True", ignoreCase = true)
    }

private fun extractRoles(node: V1Node): List<String> {
    val labels = node.metadata?.labels ?: return emptyList()
    val roles = labels
        .filterKeys { it.startsWith("node-role.kubernetes.io/") }
        .keys
        .map { it.substringAfter('/') }
        .filter { it.isNotBlank() }
    return if (roles.isEmpty()) emptyList() else roles
}
