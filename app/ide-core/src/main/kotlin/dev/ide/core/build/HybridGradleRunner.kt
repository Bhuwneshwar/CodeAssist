package dev.ide.core.build

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path

/**
 * Pure-JVM Hybrid Gradle Runner (Phase 4):
 * 1. Detects `.git/config` `origin` GitHub repository slug + `.git/HEAD` current branch.
 * 2. Discovers `.github/workflows/*.yml`, generates a starter Android Gradle CI workflow, dispatches
 *    `workflow_dispatch`, and polls workflow runs, job steps, and uploaded artifacts via GitHub REST API.
 * 3. Runs local shell Gradle commands (`./gradlew ...` / custom tasks) with live line streaming when a
 *    local Gradle wrapper or Termux Gradle installation is available.
 *
 * Strictly adheres to Android API 26 floor (uses `Files.readAllBytes`/`Files.write` with UTF-8).
 */
object HybridGradleRunner {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private const val API_BASE = "https://api.github.com"

    data class GitHubRepoInfo(
        val owner: String,
        val repo: String,
        val branch: String,
        val remoteUrl: String,
    )

    data class WorkflowDef(
        val id: Long = 0L,
        val name: String,
        val path: String,
        val fileName: String,
        val supportsDispatch: Boolean = true,
    )

    data class CloudStep(
        val name: String,
        val status: String,
        val conclusion: String,
    )

    data class CloudRun(
        val id: Long,
        val name: String,
        val status: String,
        val conclusion: String,
        val branch: String,
        val url: String,
        val createdAt: String,
        val steps: List<CloudStep> = emptyList(),
        val artifacts: List<CloudArtifact> = emptyList(),
    )

    data class CloudArtifact(
        val id: Long,
        val name: String,
        val sizeBytes: Long,
        val url: String,
    )

    /** Parse `owner`, `repo`, and current branch from `<projectRoot>/.git/config` & `.git/HEAD`. */
    fun detectGitHubRepo(projectRoot: Path?): GitHubRepoInfo? {
        if (projectRoot == null || !Files.isDirectory(projectRoot)) return null
        val gitDir = projectRoot.resolve(".git")
        val cfgFile = gitDir.resolve("config")
        if (!Files.isRegularFile(cfgFile)) return null
        val cfgText = String(Files.readAllBytes(cfgFile), Charsets.UTF_8)
        val remoteUrls = parseGitRemotes(cfgText)
        val chosenUrl = remoteUrls["origin"] ?: remoteUrls.values.firstOrNull() ?: return null
        val slug = parseGitHubSlug(chosenUrl) ?: return null

        val headFile = gitDir.resolve("HEAD")
        val branch = if (Files.isRegularFile(headFile)) {
            val rawHead = String(Files.readAllBytes(headFile), Charsets.UTF_8).trim()
            if (rawHead.startsWith("ref: refs/heads/")) rawHead.removePrefix("ref: refs/heads/").trim() else "main"
        } else {
            "main"
        }
        return GitHubRepoInfo(
            owner = slug.first,
            repo = slug.second,
            branch = branch.ifEmpty { "main" },
            remoteUrl = chosenUrl,
        )
    }

    internal fun parseGitRemotes(configText: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var currentRemote: String? = null
        val headerRe = Regex("""^\[remote\s+"([^"]+)"]""", RegexOption.IGNORE_CASE)
        for (rawLine in configText.lineSequence()) {
            val line = rawLine.trim()
            val hm = headerRe.find(line)
            if (hm != null) {
                currentRemote = hm.groupValues[1]
            } else if (line.startsWith("[")) {
                currentRemote = null
            } else if (currentRemote != null && line.startsWith("url")) {
                val url = line.substringAfter('=', "").trim()
                if (url.isNotEmpty()) result[currentRemote] = url
            }
        }
        return result
    }

    internal fun parseGitHubSlug(remoteUrl: String): Pair<String, String>? {
        val clean = remoteUrl.trim().removeSuffix(".git").removeSuffix("/")
        val httpsRe = Regex("""https?://(?:[^@]+@)?github\.com/([^/]+)/([^/]+)""", RegexOption.IGNORE_CASE)
        httpsRe.find(clean)?.let { return it.groupValues[1] to it.groupValues[2] }
        val sshRe = Regex("""git@github\.com:([^/]+)/([^/]+)""", RegexOption.IGNORE_CASE)
        sshRe.find(clean)?.let { return it.groupValues[1] to it.groupValues[2] }
        return null
    }

    /** Scan local `.github/workflows/*.yml|yaml` files in [projectRoot]. */
    fun discoverLocalWorkflows(projectRoot: Path?): List<WorkflowDef> {
        if (projectRoot == null) return emptyList()
        val dir = projectRoot.resolve(".github").resolve("workflows")
        if (!Files.isDirectory(dir)) return emptyList()
        val files = dir.toFile().listFiles { f ->
            f.isFile && (f.name.endsWith(".yml") || f.name.endsWith(".yaml"))
        }?.sortedBy { it.name } ?: return emptyList()
        return files.map { file ->
            val content = String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)
            val name = content.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("name:") }
                ?.substringAfter("name:")
                ?.trim()
                ?.trim('"', '\'')
                ?.takeIf { it.isNotEmpty() }
                ?: file.name
            WorkflowDef(
                name = name,
                path = ".github/workflows/${file.name}",
                fileName = file.name,
                supportsDispatch = content.contains("workflow_dispatch"),
            )
        }
    }

    /** Write a ready-to-use GitHub Actions Android Gradle CI workflow into [projectRoot]. */
    fun createStarterWorkflow(projectRoot: Path): Path {
        val wfDir = projectRoot.resolve(".github").resolve("workflows")
        Files.createDirectories(wfDir)
        val out = wfDir.resolve("rebyb-cloud-build.yml")
        val yaml = """
            name: RebyB Cloud Gradle Build

            on:
              workflow_dispatch:
                inputs:
                  gradleTask:
                    description: 'Gradle task to run'
                    required: true
                    default: 'assembleDebug'

            jobs:
              gradle-build:
                runs-on: ubuntu-latest
                steps:
                  - uses: actions/checkout@v4
                  - uses: actions/setup-java@v4
                    with:
                      distribution: temurin
                      java-version: 17
                  - uses: gradle/actions/setup-gradle@v4
                  - name: Grant gradlew execute permission
                    run: chmod +x ./gradlew
                  - name: Run Gradle task
                    run: ./gradlew ${'$'}{{ inputs.gradleTask || 'assembleDebug' }} --no-daemon --stacktrace
                  - name: Upload APKs / AABs
                    if: always()
                    uses: actions/upload-artifact@v4
                    with:
                      name: cloud-build-outputs
                      path: |
                        **/build/outputs/apk/**/*.apk
                        **/build/outputs/bundle/**/*.aab
                      if-no-files-found: ignore
        """.trimIndent() + "\n"
        Files.write(out, yaml.toByteArray(Charsets.UTF_8))
        return out
    }

    /** Fetch remote GitHub Actions workflows for [owner]/[repo]. */
    fun fetchRemoteWorkflows(owner: String, repo: String, token: String): Result<List<WorkflowDef>> = runCatching {
        val body = httpGet("$API_BASE/repos/$owner/$repo/actions/workflows", token)
        val root = json.parseToJsonElement(body).jsonObject
        val arr = (root["workflows"] as? JsonArray) ?: JsonArray(emptyList())
        arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val path = o.str("path")
            WorkflowDef(
                id = o.long("id"),
                name = o.str("name").ifBlank { path.substringAfterLast('/') },
                path = path,
                fileName = path.substringAfterLast('/'),
                supportsDispatch = true,
            )
        }
    }

    /** Trigger a GitHub Actions `workflow_dispatch` event. */
    fun dispatchWorkflow(
        owner: String,
        repo: String,
        workflowIdOrFile: String,
        ref: String,
        token: String,
        inputs: Map<String, String> = emptyMap(),
    ): Result<Unit> = runCatching {
        val inputPairs = inputs.entries.joinToString(",") { (k, v) -> "${quote(k)}:${quote(v)}" }
        val payload = if (inputs.isEmpty()) {
            "{\"ref\":${quote(ref)}}"
        } else {
            "{\"ref\":${quote(ref)},\"inputs\":{$inputPairs}}"
        }
        httpPost("$API_BASE/repos/$owner/$repo/actions/workflows/$workflowIdOrFile/dispatches", token, payload)
    }

    /** Fetch recent workflow runs along with top job steps & artifacts for the newest run. */
    fun fetchRuns(owner: String, repo: String, token: String, limit: Int = 8): Result<List<CloudRun>> = runCatching {
        val body = httpGet("$API_BASE/repos/$owner/$repo/actions/runs?per_page=$limit", token)
        val root = json.parseToJsonElement(body).jsonObject
        val arr = (root["workflow_runs"] as? JsonArray) ?: JsonArray(emptyList())
        val baseRuns = arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            CloudRun(
                id = o.long("id"),
                name = o.str("name"),
                status = o.str("status"),
                conclusion = o.str("conclusion"),
                branch = o.str("head_branch"),
                url = o.str("html_url"),
                createdAt = o.str("created_at"),
            )
        }
        baseRuns.mapIndexed { idx, run ->
            if (idx > 1) run else run.copy(
                steps = runCatching { fetchRunSteps(owner, repo, run.id, token) }.getOrDefault(emptyList()),
                artifacts = runCatching { fetchRunArtifacts(owner, repo, run.id, token) }.getOrDefault(emptyList()),
            )
        }
    }

    private fun fetchRunSteps(owner: String, repo: String, runId: Long, token: String): List<CloudStep> {
        val body = httpGet("$API_BASE/repos/$owner/$repo/actions/runs/$runId/jobs", token)
        val root = json.parseToJsonElement(body).jsonObject
        val jobs = (root["jobs"] as? JsonArray) ?: return emptyList()
        val out = ArrayList<CloudStep>()
        for (jEl in jobs) {
            val jo = jEl as? JsonObject ?: continue
            val steps = (jo["steps"] as? JsonArray) ?: continue
            for (sEl in steps) {
                val so = sEl as? JsonObject ?: continue
                out += CloudStep(
                    name = so.str("name"),
                    status = so.str("status"),
                    conclusion = so.str("conclusion"),
                )
            }
        }
        return out
    }

    private fun fetchRunArtifacts(owner: String, repo: String, runId: Long, token: String): List<CloudArtifact> {
        val body = httpGet("$API_BASE/repos/$owner/$repo/actions/runs/$runId/artifacts", token)
        val root = json.parseToJsonElement(body).jsonObject
        val arr = (root["artifacts"] as? JsonArray) ?: return emptyList()
        return arr.mapNotNull { el ->
            val ao = el as? JsonObject ?: return@mapNotNull null
            CloudArtifact(
                id = ao.long("id"),
                name = ao.str("name"),
                sizeBytes = ao.long("size_in_bytes"),
                url = ao.str("archive_download_url"),
            )
        }
    }

    /** Run a local shell / `./gradlew` command inside [workDir], streaming merged stdout+stderr lines. */
    fun runLocalCommand(
        workDir: File,
        command: String,
        onProcess: (Process) -> Unit = {},
        onLine: (String) -> Unit,
    ): Result<Int> = runCatching {
        val shellBin = if (File("/system/bin/sh").canExecute()) "/system/bin/sh" else "/bin/sh"
        val proc = ProcessBuilder(shellBin, "-c", command)
            .directory(workDir)
            .redirectErrorStream(true)
            .start()
        onProcess(proc)
        BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { br ->
            var line: String?
            while (br.readLine().also { line = it } != null) {
                onLine(line.orEmpty())
            }
        }
        proc.waitFor()
    }

    private fun httpGet(url: String, token: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "RebyB-CodeAssist")
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
        }
        return readHttpResponse(conn)
    }

    private fun httpPost(url: String, token: String, body: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "RebyB-CodeAssist")
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        return readHttpResponse(conn)
    }

    private fun readHttpResponse(conn: HttpURLConnection): String {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        val text = stream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
        if (code !in 200..299) {
            val msg = runCatching { json.parseToJsonElement(text).jsonObject.str("message") }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: text.take(240)
            throw IllegalStateException("GitHub API HTTP $code: $msg")
        }
        return text
    }

    private fun quote(s: String): String = buildString(s.length + 2) {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(c)
            }
        }
        append('"')
    }

    private fun JsonObject.str(k: String): String =
        this[k]?.jsonPrimitive?.content?.takeIf { it != "null" }.orEmpty()

    private fun JsonObject.long(k: String): Long =
        this[k]?.jsonPrimitive?.longOrNull ?: 0L
}
