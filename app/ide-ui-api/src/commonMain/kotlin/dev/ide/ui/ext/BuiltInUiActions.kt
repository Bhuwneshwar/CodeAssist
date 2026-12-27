package dev.ide.ui.ext

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.ide.ui.backend.UiActionPlaces
import dev.ide.ui.backend.UiSeverity
import dev.ide.ui.icons.IconTint

/**
 * The IDE's built-in UI contributions (the "More" menu + command-palette UI-navigation commands, and the
 * editor tab strip's status dots), contributed through the [UiPlugin] model the same way an in-UI plugin
 * would — the IDE dogfooding its own UI-contribution API. Loaded once per process by [UiPluginHost].
 */
object BuiltInUiPlugin : UiPlugin {
    override val id = "ide-ui"

    override fun contributeUi(scope: UiContributionScope) {
        val palette = UiActionPlaces.COMMAND_PALETTE
        // Every built-in is in the palette, so any command can be found by typing. The other surfaces carry
        // only the screens a project is configured from:
        //
        // - the wide layout's left stripe shows Modules and Icon Manager as buttons in its lower group, next to
        //   Settings (the stripe's own gear) and the Build and Logs bottom tool windows (also its own buttons);
        // - the phone has no stripe, so its More sheet lists those screens, Logs and Settings & Tools.
        //
        // Theme, re-index and dependencies have a home elsewhere (Settings, the index chip, Modules), and Close
        // project is the top bar's back arrow, so they are palette-only.
        val more = UiActionPlaces.MORE_MENU
        val stripe = UiActionPlaces.TOOL_STRIPE
        val screen = setOf(more, stripe, palette)

        scope.action(
            SimpleUiAction(
                "ui.hub",
                "Settings",
                setOf(more, palette),
                "Settings · code style · SDK manager · keystore manager",
                "gear",
                10
            ) {
                it.navigate(UiDestinations.HUB)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.modules",
                "Modules",
                screen,
                "Add/remove modules · Java version · dependencies · repositories",
                "layers",
                20
            ) {
                it.navigate(UiDestinations.MODULES)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.icons",
                "Icon Manager",
                screen,
                "Browse and import icons, and change the app icon",
                "image",
                22
            ) {
                it.navigate(UiDestinations.ICONS)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.dependencies",
                "Manage dependencies",
                setOf(palette),
                iconId = "layers",
                order = 25
            ) {
                it.navigate(UiDestinations.DEPENDENCIES)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.reindex",
                "Re-index project",
                setOf(palette),
                "Rebuild symbol & completion indexes",
                "refresh",
                40
            ) {
                it.backend.search.reindex()
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.optimizeImports",
                "Optimize All Imports",
                setOf(more, palette),
                "Sort & clean unused imports across every Kotlin & Java file",
                "analysis",
                41
            ) {
                it.optimizeAllImports()
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.inspectCode",
                "Inspect Code",
                setOf(more, palette),
                "Project-wide errors, hardcoded text, risky APIs & TODOs",
                "search",
                42
            ) {
                it.navigate(UiDestinations.INSPECT_CODE)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.translations",
                "Translations Editor",
                setOf(more, palette),
                "Edit localized res/values strings.xml across all languages",
                "file",
                43
            ) {
                it.navigate(UiDestinations.TRANSLATIONS)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.mergedManifest",
                "Merged Manifest",
                setOf(more, palette),
                "Inspect merged manifest, library permissions & exported audit",
                "layers",
                44
            ) {
                it.navigate(UiDestinations.MERGED_MANIFEST)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.apkAnalyzer",
                "APK Analyzer",
                setOf(more, palette),
                "Inspect APK size, DEX counts, native ABIs, and manifest",
                "box",
                45
            ) {
                it.navigate(UiDestinations.APK_ANALYZER)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.hybridGradle",
                "Hybrid & Cloud Build",
                setOf(more, palette),
                "GitHub Actions cloud Gradle builds & local shell runner",
                "upload",
                46
            ) {
                it.navigate(UiDestinations.HYBRID_GRADLE)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.wirelessAdb",
                "Wireless ADB & Shell",
                setOf(more, palette),
                "Pair on Wi-Fi, silent install, androidTest, shell & Logcat",
                "terminal",
                47
            ) {
                it.navigate(UiDestinations.WIRELESS_ADB)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.appInspector",
                "App Inspector",
                setOf(more, palette),
                "Live SQLite DBs, SharedPreferences, View hierarchy & Network",
                "eye",
                48
            ) {
                it.navigate(UiDestinations.APP_INSPECTOR)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.profiler",
                "Performance Profiler",
                setOf(more, palette),
                "Real-time CPU, Heap/PSS memory, FPS & jank charts",
                "analysis",
                49
            ) {
                it.navigate(UiDestinations.PROFILER)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.logs",
                "View logs",
                setOf(more, palette),
                "Editor, analysis & build logs — share when something's off",
                "logs",
                50
            ) {
                it.navigate(UiDestinations.LOGS)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.r8Studio",
                "R8 & ProGuard Studio",
                setOf(more, palette),
                "Retrace obfuscated crash traces & manage keep rules",
                "code",
                55
            ) {
                it.navigate(UiDestinations.R8_STUDIO)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.releaseWizard",
                "Release & .aab Wizard",
                setOf(more, palette),
                "Play Store preflight checklist, keystore & .aab build",
                "upload",
                56
            ) {
                it.navigate(UiDestinations.RELEASE_WIZARD)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.externalAgents",
                "External AI Agents",
                setOf(more, palette),
                "OpenCode & Google Antigravity (MCP / HTTP / Termux)",
                "sparkle",
                57
            ) {
                it.navigate(UiDestinations.EXTERNAL_AGENTS)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.terminal",
                "Inbuilt Terminal",
                setOf(more, palette),
                "Separate multi-tab shell (Ubuntu, Local & ADB)",
                "terminal",
                58
            ) {
                it.navigate(UiDestinations.TERMINAL)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.browser",
                "Inbuilt Browser",
                setOf(more, palette),
                "Developer WebView with localhost & JS console",
                "code",
                59
            ) {
                it.navigate(UiDestinations.BROWSER)
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.toggleTheme",
                "Toggle theme",
                setOf(palette),
                "Switch between light and dark",
                "eye",
                60
            ) {
                it.toggleTheme()
            },
        )
        scope.action(
            SimpleUiAction(
                "ui.closeProject",
                "Close project",
                setOf(palette),
                "Back to all projects",
                "close",
                70
            ) {
                it.navigate(UiDestinations.PROJECTS)
            },
        )

        contributeTabDecorations(scope)
    }

    /**
     * The status dots the IDE itself puts on editor tabs, contributed through the same seam a plugin uses.
     *
     * They are ordered by how much they want the user to act: a file that changed underneath an unsaved tab
     * first (that tab's edits and the file on disk have diverged), then the errors and warnings analysis
     * found, then what the last build reported. One tab shows one dot, so the first of these that applies
     * takes it.
     */
    private fun contributeTabDecorations(scope: UiContributionScope) {
        scope.tabDecoration(
            TabDecorationContribution("ui.tab.stale", order = 50) { tab ->
                if (tab.staleOnDisk) {
                    TabDecoration(IconTint.Info, "changed on disk since you edited it")
                } else {
                    null
                }
            },
        )
        // Errors are filled: the file does not compile. Warnings are a ring, both because they are not
        // urgent and because a filled amber dot is already spoken for by unsaved changes.
        scope.tabDecoration(
            TabDecorationContribution("ui.tab.problems", order = 100) { tab ->
                when {
                    tab.errorCount > 0 -> TabDecoration(IconTint.Error, count(tab.errorCount, "error"))
                    tab.warningCount > 0 ->
                        TabDecoration(IconTint.Warning, count(tab.warningCount, "warning"), TabDotStyle.Outlined)

                    else -> null
                }
            },
        )
        // What a build reported, for the errors analysis does not produce itself: a resource, dex, or
        // packaging failure, or a compiler error the editor's analyzer does not model. Ordered below live
        // analysis, which is the fresher account of the file.
        scope.tabDecoration(
            TabDecorationContribution("ui.tab.buildErrors", order = 120) { tab ->
                val build by tab.backend.build.buildState.collectAsState()
                val errors = remember(build.diagnostics, tab.path) {
                    build.diagnostics.count { it.severity == UiSeverity.Error && it.file == tab.path }
                }
                if (errors > 0) TabDecoration(IconTint.Error, count(errors, "build error")) else null
            },
        )
    }

    private fun count(n: Int, noun: String): String = if (n == 1) "1 $noun" else "$n ${noun}s"
}
