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
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream

/**
 * Pure-JVM Hybrid Gradle Runner (Phase 4):
 * 1. Detects `.git/config` `origin` GitHub repository slug + `.git/HEAD` current branch.
 * 2. Discovers `.github/workflows/<name>.yml`, generates a starter Android Gradle CI workflow, dispatches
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

    data class CloudJob(
        val id: Long,
        val name: String,
        val status: String,
        val conclusion: String,
        val steps: List<CloudStep> = emptyList(),
    )

    data class CloudAnnotation(
        val path: String,
        val startLine: Int,
        val startColumn: Int,
        val level: String,
        val message: String,
    )

    enum class ArtifactKind { DEBUG_APK, RELEASE_APK, UNSIGNED_APK, AAB }

    data class ExtractedArtifact(
        val path: String,
        val fileName: String,
        val sizeBytes: Long,
        val kind: ArtifactKind,
    )

    data class HttpTextResponse(
        val body: String,
        val rateLimitRemaining: Int? = null,
    )

    const val STARTER_WORKFLOW_FILE = "androm-cloud-build.yml"
    const val LEGACY_WORKFLOW_FILE = "rebyb-cloud-build.yml"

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

    /** Scan local `.github/workflows` YAML files in [projectRoot]. */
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

    /** Create a safe `.gitignore` if missing so builds, caches, and keystores are never pushed to GitHub. */
    fun ensureGitIgnore(projectRoot: Path): Boolean {
        val gitIgnore = projectRoot.resolve(".gitignore")
        if (Files.isRegularFile(gitIgnore)) return false
        val content = """
            build/
            .gradle/
            local.properties
            .idea/
            *.jks
            *.keystore
            .DS_Store
        """.trimIndent() + "\n"
        Files.write(gitIgnore, content.toByteArray(Charsets.UTF_8))
        return true
    }

    /** Write a ready-to-use GitHub Actions Android Gradle CI workflow into [projectRoot]. */
    fun createStarterWorkflow(
        projectRoot: Path,
        compileSdk: Int? = null,
    ): Path {
        val wfDir = projectRoot.resolve(".github").resolve("workflows")
        Files.createDirectories(wfDir)
        val detectedSdk = compileSdk ?: EmbeddedLinuxDiagnostics.inspectProject(projectRoot.toFile()).compileSdk ?: 36
        val javaVer = if (detectedSdk >= 35) 21 else 17
        val buildTools = "${detectedSdk}.0.0"
        val out = wfDir.resolve(STARTER_WORKFLOW_FILE)
        val yaml = """
            name: Androm Studio Cloud Build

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
                      java-version: $javaVer
                  - uses: android-actions/setup-android@v3
                    with:
                      packages: "platform-tools platforms;android-$detectedSdk build-tools;$buildTools"
                  - uses: gradle/actions/setup-gradle@v4
                  - name: Run Gradle task
                    env:
                      TASK: ${'$'}{{ inputs.gradleTask || 'assembleDebug' }}
                    run: |
                      if [ -f ./gradlew ]; then
                        chmod +x ./gradlew
                        ./gradlew "${'$'}TASK" --no-daemon --stacktrace
                      else
                        gradle "${'$'}TASK" --no-daemon --stacktrace
                      fi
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

    /** Fetch a single workflow run with its jobs, steps, artifacts, and remaining GitHub API quota. */
    fun fetchRunDetail(
        owner: String,
        repo: String,
        runId: Long,
        token: String,
    ): Result<Pair<CloudRun, Int?>> = runCatching {
        val resp = httpGetWithMeta("$API_BASE/repos/$owner/$repo/actions/runs/$runId", token)
        val o = json.parseToJsonElement(resp.body).jsonObject
        val jobs = runCatching { fetchRunJobs(owner, repo, runId, token).getOrDefault(emptyList()) }.getOrDefault(emptyList())
        val arts = runCatching { fetchRunArtifacts(owner, repo, runId, token) }.getOrDefault(emptyList())
        val run = CloudRun(
            id = o.long("id"),
            name = o.str("name"),
            status = o.str("status"),
            conclusion = o.str("conclusion"),
            branch = o.str("head_branch"),
            url = o.str("html_url"),
            createdAt = o.str("created_at"),
            steps = jobs.flatMap { it.steps },
            artifacts = arts,
        )
        run to resp.rateLimitRemaining
    }

    /** Fetch all jobs (including job IDs for log/annotation retrieval) for a workflow run. */
    fun fetchRunJobs(owner: String, repo: String, runId: Long, token: String): Result<List<CloudJob>> = runCatching {
        val body = httpGet("$API_BASE/repos/$owner/$repo/actions/runs/$runId/jobs", token)
        val root = json.parseToJsonElement(body).jsonObject
        val jobs = (root["jobs"] as? JsonArray) ?: return@runCatching emptyList()
        jobs.mapNotNull { jEl ->
            val jo = jEl as? JsonObject ?: return@mapNotNull null
            val stepsArr = (jo["steps"] as? JsonArray) ?: JsonArray(emptyList())
            val steps = stepsArr.mapNotNull { sEl ->
                val so = sEl as? JsonObject ?: return@mapNotNull null
                CloudStep(
                    name = so.str("name"),
                    status = so.str("status"),
                    conclusion = so.str("conclusion"),
                )
            }
            CloudJob(
                id = jo.long("id"),
                name = jo.str("name"),
                status = jo.str("status"),
                conclusion = jo.str("conclusion"),
                steps = steps,
            )
        }
    }

    /** Fetch GitHub Check-Run annotations for a job ID (exact file/line/message metadata). */
    fun fetchCheckRunAnnotations(owner: String, repo: String, jobId: Long, token: String): Result<List<CloudAnnotation>> = runCatching {
        val body = httpGet("$API_BASE/repos/$owner/$repo/check-runs/$jobId/annotations", token)
        val arr = json.parseToJsonElement(body) as? JsonArray ?: return@runCatching emptyList()
        arr.mapNotNull { el ->
            val ao = el as? JsonObject ?: return@mapNotNull null
            CloudAnnotation(
                path = ao.str("path"),
                startLine = ao.long("start_line").toInt(),
                startColumn = ao.long("start_column").toInt().coerceAtLeast(1),
                level = ao.str("annotation_level"),
                message = ao.str("message"),
            )
        }
    }

    /**
     * Resolve a GitHub API `302` redirect (logs/artifacts) WITHOUT forwarding the `Authorization` header
     * to the signed external storage host (Azure Blob / S3).
     */
    fun resolveRedirectWithoutAuth(apiUrl: String, token: String): String {
        val conn = (URI(apiUrl).toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "Androm-Studio")
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
        }
        try {
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                if (!loc.isNullOrBlank()) return URI(apiUrl).resolve(loc).toString()
                error("GitHub redirect ($code) missing Location header")
            }
            if (code in 200..299) return apiUrl
            val errText = (conn.errorStream ?: conn.inputStream)?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
            error("GitHub API HTTP $code: ${errText.take(240)}")
        } finally {
            conn.disconnect()
        }
    }

    /** Download a job's plain-text log safely (token stripped on redirect, capped to [maxBytes]). */
    fun fetchJobLogs(
        owner: String,
        repo: String,
        jobId: Long,
        token: String,
        maxBytes: Int = 1_048_576,
    ): Result<String> = runCatching {
        val apiUrl = "$API_BASE/repos/$owner/$repo/actions/jobs/$jobId/logs"
        val finalUrl = resolveRedirectWithoutAuth(apiUrl, token)
        val conn = (URI(finalUrl).toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "Androm-Studio")
            // Only send token if GitHub did not redirect to external signed storage.
            if (finalUrl == apiUrl && token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${token.trim()}")
            }
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("Failed to fetch job log: HTTP $code")
            val bytes = conn.inputStream.use { inp ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    // Keep only the newest tail window if a build log is huge.
                    if (out.size() > maxBytes * 2) {
                        val all = out.toByteArray()
                        out.reset()
                        out.write(all, all.size - maxBytes, maxBytes)
                    }
                }
                val all = out.toByteArray()
                if (all.size > maxBytes) all.copyOfRange(all.size - maxBytes, all.size) else all
            }
            String(bytes, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Download a GitHub Actions artifact ZIP with token-safe redirect handling + HTTP `Range` resume.
     */
    fun downloadArtifactZip(
        owner: String,
        repo: String,
        artifactId: Long,
        token: String,
        destZip: File,
        partZip: File = File(destZip.parentFile ?: File("."), "${destZip.name}.part"),
        isCancelled: () -> Boolean = { false },
        onProgress: (EmbeddedLinuxInstaller.DownloadProgress) -> Unit = {},
    ): Result<File> = runCatching {
        val apiUrl = "$API_BASE/repos/$owner/$repo/actions/artifacts/$artifactId/zip"
        val signedUrl = resolveRedirectWithoutAuth(apiUrl, token)
        EmbeddedLinuxInstaller.downloadWithResume(
            url = signedUrl,
            expectedSha256 = "",
            destFile = destZip,
            partFile = partZip,
            isCancelled = isCancelled,
            onProgress = onProgress,
        ).getOrThrow()
    }

    /**
     * Safely extract `.apk` and `.aab` files from a downloaded artifact ZIP (rejecting `..` traversal)
     * and classify each file as [ArtifactKind.DEBUG_APK], [ArtifactKind.RELEASE_APK],
     * [ArtifactKind.UNSIGNED_APK], or [ArtifactKind.AAB].
     */
    fun extractCloudArtifacts(zipFile: File, destDir: File): Result<List<ExtractedArtifact>> = runCatching {
        if (!destDir.exists() && !destDir.mkdirs()) error("Cannot create ${destDir.absolutePath}")
        val rootPath = destDir.toPath().toAbsolutePath().normalize()
        val found = ArrayList<ExtractedArtifact>()
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val cleanName = entry.name.replace('\\', '/').substringAfterLast('/')
                val lower = cleanName.lowercase()
                if (!lower.endsWith(".apk") && !lower.endsWith(".aab")) continue
                val rel = EmbeddedLinuxInstaller.normalizeGuestRelPath(cleanName)
                if (rel.isEmpty()) continue
                val targetPath = rootPath.resolve(rel).normalize()
                if (!targetPath.startsWith(rootPath)) throw SecurityException("Artifact entry escapes destDir: ${entry.name}")
                val targetFile = targetPath.toFile()
                targetFile.outputStream().use { out -> zis.copyTo(out) }
                found += ExtractedArtifact(
                    path = targetFile.absolutePath,
                    fileName = cleanName,
                    sizeBytes = targetFile.length(),
                    kind = classifyArtifact(targetFile),
                )
            }
        }
        found
    }

    fun classifyArtifact(file: File): ArtifactKind {
        val lower = file.name.lowercase()
        if (lower.endsWith(".aab")) return ArtifactKind.AAB
        if (lower.contains("unsigned")) return ArtifactKind.UNSIGNED_APK
        val hasV1Sig = runCatching {
            java.util.zip.ZipFile(file).use { zf ->
                val en = zf.entries()
                var found = false
                while (en.hasMoreElements()) {
                    val n = en.nextElement().name.uppercase()
                    if (n.startsWith("META-INF/") && (n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC"))) {
                        found = true; break
                    }
                }
                found
            }
        }.getOrDefault(false)
        val hasV2Block = runCatching { hasApkSigningBlock(file) }.getOrDefault(false)
        if (!hasV1Sig && !hasV2Block) return ArtifactKind.UNSIGNED_APK
        return if (lower.contains("release")) ArtifactKind.RELEASE_APK else ArtifactKind.DEBUG_APK
    }

    /** Check for the APK Signature Scheme v2/v3 magic ("APK Sig Block 42") right before the ZIP EOCD. */
    private fun hasApkSigningBlock(file: File): Boolean {
        val len = file.length()
        if (len < 64L) return false
        java.io.RandomAccessFile(file, "r").use { raf ->
            val tailSize = minOf(len, 65557L).toInt()
            val tail = ByteArray(tailSize)
            raf.seek(len - tailSize)
            raf.readFully(tail)
            var eocd = -1
            for (i in tailSize - 22 downTo 0) {
                if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4b.toByte() &&
                    tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
                ) {
                    eocd = i; break
                }
            }
            if (eocd < 0 || eocd + 20 > tailSize) return false
            val cdOffset = (tail[eocd + 16].toLong() and 0xFFL) or
                ((tail[eocd + 17].toLong() and 0xFFL) shl 8) or
                ((tail[eocd + 18].toLong() and 0xFFL) shl 16) or
                ((tail[eocd + 19].toLong() and 0xFFL) shl 24)
            if (cdOffset < 24L || cdOffset > len) return false
            val magic = ByteArray(16)
            raf.seek(cdOffset - 16L)
            raf.readFully(magic)
            return String(magic, Charsets.US_ASCII) == "APK Sig Block 42"
        }
    }

    private fun fetchRunSteps(owner: String, repo: String, runId: Long, token: String): List<CloudStep> =
        fetchRunJobs(owner, repo, runId, token).getOrDefault(emptyList()).flatMap { it.steps }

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

    private fun httpGet(url: String, token: String): String =
        httpGetWithMeta(url, token).body

    private fun httpGetWithMeta(url: String, token: String): HttpTextResponse {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "Androm-Studio")
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
        }
        val remaining = conn.getHeaderField("X-RateLimit-Remaining")?.toIntOrNull()
        return HttpTextResponse(readHttpResponse(conn), remaining)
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
            setRequestProperty("User-Agent", "Androm-Studio")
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
