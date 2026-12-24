package dev.ide.core.agent

import dev.ide.agent.AgentTool
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.ToolSpec
import dev.ide.agent.toolSchema
import dev.ide.core.IdeServices
import dev.ide.core.applog.CrashStackParser

/**
 * Read-only crash inspection tools (`list_crashes`, `get_crash_detail`) shared by the built-in agent and the
 * embedded MCP server, so **OpenCode** and **Google Antigravity** can inspect Zero-ADB debug app crashes, ANRs,
 * ExitInfo reports, and grouped non-fatals directly from RebyB Code Assist.
 */
internal object CrashTools {

    const val PROMPT = """
        - Use list_crashes and get_crash_detail to inspect crashes, launch failures, ANRs, native exits, and
          grouped non-fatal errors captured from the user's debug app without ADB.
    """

    fun tools(engine: () -> IdeServices?): List<AgentTool> = listOf(
        object : AgentTool {
            override val spec = ToolSpec(
                name = "list_crashes",
                description = "List recent crashes, launch crashes, ANRs, native exits (API 30+), and grouped non-fatal errors captured from the running/prior debug app without ADB.",
                parameters = toolSchema {
                    integer("limit", "Maximum number of crash summaries to return (default 20).", required = false)
                },
            )
            override val mutating = false
            override fun summarize(args: ToolArgs) = "list captured app crashes"

            override suspend fun execute(args: ToolArgs): ToolExecutionResult {
                val svc = engine() ?: return ToolExecutionResult.error("No project is open.")
                val limit = (args.optInt("limit") ?: 20).coerceIn(1, 50)
                val crashes = svc.appLogState.value.crashes.take(limit)
                if (crashes.isEmpty()) {
                    return ToolExecutionResult.ok("No crashes or runtime errors have been captured yet for this project.")
                }
                val text = buildString {
                    append("Captured crashes (").append(crashes.size).append("):\n")
                    crashes.forEach { c ->
                        val top = CrashStackParser.topProjectFrame(c.stackTrace, c.packageName)
                        val loc = top?.fileName?.let { f -> if (top.lineNumber > 0) "$f:${top.lineNumber}" else f }.orEmpty()
                        append("- id=").append(c.id)
                            .append(" | kind=").append(c.kind.name)
                            .append(" | ").append(c.exceptionClass.ifBlank { c.kind.name })
                        if (loc.isNotEmpty()) append(" @ ").append(loc)
                        if (c.message.isNotBlank()) append(": ").append(c.message.replace('\n', ' ').take(140))
                        if (c.fromExitInfo) append(" [ExitInfo]")
                        append('\n')
                    }
                }.trimEnd()
                return ToolExecutionResult.ok(text)
            }
        },
        object : AgentTool {
            override val spec = ToolSpec(
                name = "get_crash_detail",
                description = "Fetch the full stack trace, parsed project frames, device metadata, and last 50 breadcrumbs for one captured crash by id (from list_crashes).",
                parameters = toolSchema {
                    string("id", "The crash id returned by list_crashes.", required = true)
                },
            )
            override val mutating = false
            override fun summarize(args: ToolArgs) = "inspect crash ${args.optString("id").orEmpty()}"

            override suspend fun execute(args: ToolArgs): ToolExecutionResult {
                val svc = engine() ?: return ToolExecutionResult.error("No project is open.")
                val id = args.optString("id")?.trim().orEmpty()
                if (id.isEmpty()) return ToolExecutionResult.error("Parameter 'id' is required.")
                val crash = svc.appLogState.value.crashes.firstOrNull { it.id == id }
                    ?: return ToolExecutionResult.error("No crash found with id '$id'. Call list_crashes first.")
                val top = CrashStackParser.topProjectFrame(crash.stackTrace, crash.packageName)
                val text = buildString {
                    append('[').append(crash.kind.name).append("] ").append(crash.exceptionClass)
                    if (crash.message.isNotBlank()) append(": ").append(crash.message)
                    append("\npackage=").append(crash.packageName)
                        .append(" pid=").append(crash.pid)
                        .append(" thread=").append(crash.thread)
                        .append(" launch=").append(crash.isLaunchCrash)
                        .append(" exitInfo=").append(crash.fromExitInfo)
                    if (crash.activity.isNotBlank()) append(" activity=").append(crash.activity)
                    if (crash.device.isNotBlank() || crash.sdkInt > 0) {
                        append(" device=").append(crash.device).append(" API ").append(crash.sdkInt)
                    }
                    if (top?.fileName != null) {
                        append("\ntopProjectFrame=").append(top.fileName).append(':').append(top.lineNumber)
                            .append(" (").append(top.className.orEmpty()).append('.').append(top.methodName.orEmpty()).append(')')
                    }
                    append("\n\n").append(crash.stackTrace.ifBlank { "(No stack trace recorded)" })
                    if (crash.breadcrumbs.isNotEmpty()) {
                        append("\n\n--- Breadcrumbs ---\n")
                        crash.breadcrumbs.forEach { append(it).append('\n') }
                    }
                }.trimEnd()
                return ToolExecutionResult.ok(text)
            }
        },
    )
}
