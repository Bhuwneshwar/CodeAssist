package dev.ide.core.android

import dev.ide.android.support.AndroidBuildSystem
import dev.ide.android.support.AndroidFacet
import dev.ide.android.support.AndroidLibraries
import dev.ide.android.support.AndroidVariants
import dev.ide.android.support.manifest.ManifestMerger
import dev.ide.core.IdeServices
import dev.ide.model.Module
import dev.ide.model.ModuleDependency
import dev.ide.ui.backend.AuditSeverityUi
import dev.ide.ui.backend.ManifestAnalysisUi
import dev.ide.ui.backend.ManifestAuditFindingUi
import dev.ide.ui.backend.ManifestComponentUi
import dev.ide.ui.backend.ManifestDiagnosticUi
import dev.ide.ui.backend.ManifestPermissionUi
import dev.ide.ui.backend.ManifestSourceUi
import dev.ide.ui.backend.PermissionProtectionUi
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pure-JVM Android Manifest merger and security/permission analyzer.
 *
 * Reuses [ManifestMerger] from `:android-support` so the IDE displays the exact merged XML,
 * library contributions, placeholder substitutions, and permission/exported security diagnostics
 * that the on-device build pipeline feeds to `aapt2`.
 */
object ManifestAnalyzer {

    data class SourceInput(
        val label: String,
        val kind: String,
        val xml: String,
        val isOverlay: Boolean = false,
    )

    private val DANGEROUS_PERMISSIONS = setOf(
        "android.permission.CAMERA",
        "android.permission.RECORD_AUDIO",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.ACCESS_BACKGROUND_LOCATION",
        "android.permission.READ_CONTACTS",
        "android.permission.WRITE_CONTACTS",
        "android.permission.GET_ACCOUNTS",
        "android.permission.READ_CALENDAR",
        "android.permission.WRITE_CALENDAR",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE",
        "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO",
        "android.permission.READ_MEDIA_AUDIO",
        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.BLUETOOTH_SCAN",
        "android.permission.BLUETOOTH_CONNECT",
        "android.permission.BLUETOOTH_ADVERTISE",
        "android.permission.NEARBY_WIFI_DEVICES",
        "android.permission.CALL_PHONE",
        "android.permission.READ_PHONE_STATE",
        "android.permission.READ_PHONE_NUMBERS",
        "android.permission.ANSWER_PHONE_CALLS",
        "android.permission.READ_CALL_LOG",
        "android.permission.WRITE_CALL_LOG",
        "android.permission.ADD_VOICEMAIL",
        "android.permission.USE_SIP",
        "android.permission.PROCESS_OUTGOING_CALLS",
        "android.permission.SEND_SMS",
        "android.permission.RECEIVE_SMS",
        "android.permission.READ_SMS",
        "android.permission.RECEIVE_WAP_PUSH",
        "android.permission.RECEIVE_MMS",
        "android.permission.BODY_SENSORS",
        "android.permission.BODY_SENSORS_BACKGROUND",
        "android.permission.ACTIVITY_RECOGNITION",
    )

    private val SPECIAL_PERMISSIONS = setOf(
        "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.WRITE_SETTINGS",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.SCHEDULE_EXACT_ALARM",
        "android.permission.USE_EXACT_ALARM",
        "android.permission.QUERY_ALL_PACKAGES",
        "android.permission.PACKAGE_USAGE_STATS",
        "android.permission.BIND_ACCESSIBILITY_SERVICE",
        "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
        "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
        "android.permission.USE_FULL_SCREEN_INTENT",
    )

    private val SIGNATURE_PERMISSIONS = setOf(
        "android.permission.INSTALL_PACKAGES",
        "android.permission.DELETE_PACKAGES",
        "android.permission.CLEAR_APP_CACHE",
        "android.permission.READ_LOGS",
        "android.permission.WRITE_SECURE_SETTINGS",
        "android.permission.STATUS_BAR",
    )

    fun analyzeModule(
        services: IdeServices?,
        moduleName: String? = null,
        primaryOverrideXml: String? = null,
    ): ManifestAnalysisUi {
        if (services == null) {
            return if (!primaryOverrideXml.isNullOrBlank()) {
                analyzeXml(primaryOverrideXml, moduleName = moduleName ?: "Manifest")
            } else {
                ManifestAnalysisUi(error = "Open an Android project to analyze its merged manifest.")
            }
        }

        val androidModules = services.modules().filter { it.facets.get(AndroidFacet.KEY) != null }
        val moduleNames = androidModules.map { it.name }
        if (androidModules.isEmpty()) {
            return if (!primaryOverrideXml.isNullOrBlank()) {
                analyzeXml(primaryOverrideXml, moduleName = moduleName ?: "Manifest")
            } else {
                ManifestAnalysisUi(error = "No Android module found in this project.")
            }
        }

        val target = moduleName?.let { wanted -> androidModules.firstOrNull { it.name == wanted } }
            ?: androidModules.firstOrNull { it.facets.get(AndroidFacet.KEY)?.isApplication == true }
            ?: androidModules.first()
        val facet = target.facets.get(AndroidFacet.KEY)
            ?: return ManifestAnalysisUi(error = "Module '${target.name}' is not an Android module.")

        val variant = AndroidVariants.select(target, services.activeVariant(target))
            ?: AndroidVariants.defaultVariant(target)
        val variantName = variant?.name ?: "debug"
        val moduleDir = services.moduleRoot(target) ?: Paths.get(target.dir.path)
        val manifestPath = moduleDir.resolve(facet.manifest)

        val primaryXml = primaryOverrideXml
            ?: runCatching {
                if (Files.isRegularFile(manifestPath)) {
                    String(Files.readAllBytes(manifestPath), StandardCharsets.UTF_8)
                } else {
                    null
                }
            }.getOrNull()
            ?: return ManifestAnalysisUi(
                moduleName = target.name,
                variantName = variantName,
                availableModules = moduleNames,
                error = "Manifest file not found: $manifestPath",
            )

        val sources = ArrayList<SourceInput>()

        // Variant overlays (highest priority first: build type / flavor manifests).
        if (variant != null) {
            val candidates = linkedSetOf<String>()
            candidates += variant.name
            candidates += variant.buildTypeName
            candidates += variant.flavorNames
            for (name in candidates) {
                val overlayPath = moduleDir.resolve("src").resolve(name).resolve("AndroidManifest.xml")
                if (overlayPath.toAbsolutePath().normalize() == manifestPath.toAbsolutePath().normalize()) continue
                if (Files.isRegularFile(overlayPath)) {
                    val xml = runCatching { String(Files.readAllBytes(overlayPath), StandardCharsets.UTF_8) }.getOrNull()
                    if (!xml.isNullOrBlank()) {
                        sources += SourceInput("src/$name", "VARIANT", xml, isOverlay = true)
                    }
                }
            }
        }

        // Dependent local Android library modules.
        val byId = services.modules().associateBy { it.id }
        val depModules = collectModuleDeps(target, byId)
        for (dep in depModules) {
            val depFacet = dep.facets.get(AndroidFacet.KEY) ?: continue
            val depDir = services.moduleRoot(dep) ?: Paths.get(dep.dir.path)
            val depManifest = depDir.resolve(depFacet.manifest)
            if (Files.isRegularFile(depManifest)) {
                val xml = runCatching { String(Files.readAllBytes(depManifest), StandardCharsets.UTF_8) }.getOrNull()
                if (!xml.isNullOrBlank()) {
                    sources += SourceInput(":${dep.name}", "MODULE", xml, isOverlay = false)
                }
            }
        }

        // External AAR manifests resolved for the active variant.
        val explodeRoot = AndroidBuildSystem.explodedAarPath(target, variantName)
        val resolvedLibs = runCatching { AndroidLibraries.resolve(target, explodeRoot, variant?.configurations) }.getOrNull()
        if (resolvedLibs != null) {
            for (aarManifest in resolvedLibs.aarManifests) {
                if (!Files.isRegularFile(aarManifest)) continue
                val xml = runCatching { String(Files.readAllBytes(aarManifest), StandardCharsets.UTF_8) }.getOrNull() ?: continue
                val aarName = aarManifest.parent?.fileName?.toString() ?: aarManifest.toString()
                sources += SourceInput(aarName, "AAR", xml, isOverlay = false)
            }
        }

        val appId = if (variant != null) AndroidVariants.applicationId(facet, variant) else (facet.applicationId ?: facet.namespace)
        val placeholders = LinkedHashMap<String, String>()
        if (appId.isNotBlank()) {
            placeholders["applicationId"] = appId
            placeholders["packageName"] = appId
        }
        if (variant != null) {
            placeholders.putAll(AndroidVariants.manifestPlaceholders(facet, variant))
        }

        return analyzeXml(
            primaryXml = primaryXml,
            sources = sources,
            placeholders = placeholders,
            appMinSdk = facet.minSdk,
            moduleName = target.name,
            variantName = variantName,
            availableModules = moduleNames,
            facetTargetSdk = facet.targetSdk,
            facetVersionCode = facet.versionCode.takeIf { it != AndroidFacet.DEFAULT_VERSION_CODE }?.toString(),
            facetVersionName = facet.versionName.takeIf { it != AndroidFacet.DEFAULT_VERSION_NAME },
        )
    }

    fun analyzeXml(
        primaryXml: String,
        sources: List<SourceInput> = emptyList(),
        placeholders: Map<String, String> = emptyMap(),
        appMinSdk: Int? = null,
        moduleName: String = "app",
        variantName: String = "debug",
        availableModules: List<String> = emptyList(),
        facetTargetSdk: Int? = null,
        facetVersionCode: String? = null,
        facetVersionName: String? = null,
    ): ManifestAnalysisUi {
        val overlays = sources.filter { it.isOverlay }
        val libraries = sources.filter { !it.isOverlay }

        val mergedResult = runCatching {
            ManifestMerger.mergeXml(
                primary = primaryXml,
                libraries = libraries.map { it.xml },
                placeholders = placeholders,
                libraryNames = libraries.map { it.label },
                appMinSdk = appMinSdk,
                overlays = overlays.map { it.xml },
                overlayNames = overlays.map { it.label },
            )
        }.getOrElse { err ->
            return ManifestAnalysisUi(
                moduleName = moduleName,
                variantName = variantName,
                availableModules = availableModules,
                error = "Failed to merge manifest: ${err.message ?: "invalid XML"}",
                mergedXml = primaryXml,
            )
        }

        val doc = runCatching { parseXmlDom(mergedResult.xml) }.getOrNull()
        val root = doc?.documentElement

        val sourceList = buildList {
            add(summarizeSource("App manifest", "APP", primaryXml))
            for (s in sources) add(summarizeSource(s.label, s.kind, s.xml))
        }

        val permOrigin = buildPermissionOriginMap(primaryXml, sources)

        if (root == null) {
            return ManifestAnalysisUi(
                moduleName = moduleName,
                variantName = variantName,
                availableModules = availableModules,
                sources = sourceList,
                diagnostics = mergedResult.messages.map { it.toUi() },
                mergedXml = mergedResult.xml,
                error = "Merged manifest could not be parsed as XML.",
            )
        }

        val pkg = root.getAttribute("package").ifBlank { placeholders["applicationId"].orEmpty() }
        val versionCode = androidAttr(root, "versionCode").ifBlank { facetVersionCode.orEmpty() }.ifBlank { null }
        val versionName = androidAttr(root, "versionName").ifBlank { facetVersionName.orEmpty() }.ifBlank { null }

        val usesSdk = childElements(root, "uses-sdk").firstOrNull()
        val minSdk = usesSdk?.let { androidAttr(it, "minSdkVersion").toIntOrNull() } ?: appMinSdk
        val targetSdk = usesSdk?.let { androidAttr(it, "targetSdkVersion").toIntOrNull() } ?: facetTargetSdk

        val permissions = ArrayList<ManifestPermissionUi>()
        for (tag in listOf("uses-permission", "uses-permission-sdk-23")) {
            for (el in childElements(root, tag)) {
                val permName = androidAttr(el, "name")
                if (permName.isBlank()) continue
                val maxSdk = androidAttr(el, "maxSdkVersion").toIntOrNull()
                val protection = classifyPermission(permName)
                val note = when (protection) {
                    PermissionProtectionUi.DANGEROUS -> "Runtime prompt required on Android 6.0+ (API 23+)."
                    PermissionProtectionUi.SPECIAL -> "Special access setting required by Play Console / OS."
                    PermissionProtectionUi.SIGNATURE -> "Granted only to system or same-certificate apps."
                    PermissionProtectionUi.NORMAL -> if (tag == "uses-permission-sdk-23") "Requested only on API 23+." else ""
                }
                permissions += ManifestPermissionUi(
                    name = permName,
                    simpleName = permName.substringAfterLast('.'),
                    protection = protection,
                    maxSdkVersion = maxSdk,
                    introducedBy = permOrigin[permName] ?: "App manifest",
                    note = note,
                )
            }
        }

        val features = childElements(root, "uses-feature").mapNotNull { el ->
            val fname = androidAttr(el, "name").ifBlank { androidAttr(el, "glEsVersion") }
            if (fname.isBlank()) null else {
                val req = androidAttr(el, "required").ifBlank { "true" }
                "$fname (required=$req)"
            }
        }

        val appEl = childElements(root, "application").firstOrNull()
        val usesCleartext = appEl?.let { androidAttr(it, "usesCleartextTraffic") == "true" } == true
        val allowBackup = appEl?.let { attr ->
            androidAttr(attr, "allowBackup").takeIf { it.isNotBlank() }?.toBooleanStrictOrNull()
        }

        val components = ArrayList<ManifestComponentUi>()
        if (appEl != null) {
            for (kind in listOf("activity", "activity-alias", "service", "receiver", "provider")) {
                for (comp in childElements(appEl, kind)) {
                    val compName = androidAttr(comp, "name").ifBlank { "(unnamed)" }
                    val exported = androidAttr(comp, "exported").ifBlank { null }
                    val perm = androidAttr(comp, "permission").ifBlank { null }
                    val filters = childElements(comp, "intent-filter")
                    val actions = filters.flatMap { f ->
                        childElements(f, "action").mapNotNull { a -> androidAttr(a, "name").ifBlank { null } }
                    }
                    components += ManifestComponentUi(
                        kind = kind,
                        name = compName,
                        exported = exported,
                        permission = perm,
                        intentActions = actions,
                        hasIntentFilter = filters.isNotEmpty(),
                    )
                }
            }
        }

        val findings = buildSecurityAudit(
            targetSdk = targetSdk,
            usesCleartext = usesCleartext,
            allowBackup = allowBackup,
            permissions = permissions,
            components = components,
            diagnostics = mergedResult.messages,
        )

        return ManifestAnalysisUi(
            moduleName = moduleName,
            variantName = variantName,
            availableModules = availableModules,
            packageName = pkg,
            minSdk = minSdk,
            targetSdk = targetSdk,
            versionCode = versionCode,
            versionName = versionName,
            usesCleartextTraffic = usesCleartext,
            allowBackup = allowBackup,
            permissions = permissions.sortedWith(compareBy({ it.protection.ordinal }, { it.simpleName })),
            features = features,
            components = components,
            findings = findings,
            sources = sourceList,
            diagnostics = mergedResult.messages.map { it.toUi() },
            mergedXml = mergedResult.xml,
        )
    }

    private fun buildSecurityAudit(
        targetSdk: Int?,
        usesCleartext: Boolean,
        allowBackup: Boolean?,
        permissions: List<ManifestPermissionUi>,
        components: List<ManifestComponentUi>,
        diagnostics: List<ManifestMerger.Message>,
    ): List<ManifestAuditFindingUi> {
        val out = ArrayList<ManifestAuditFindingUi>()

        for (d in diagnostics) {
            if (d.severity == ManifestMerger.Severity.ERROR) {
                out += ManifestAuditFindingUi(
                    severity = AuditSeverityUi.ERROR,
                    title = "Manifest merger error",
                    detail = d.text,
                )
            }
        }

        val enforceApi31 = (targetSdk ?: 34) >= 31
        for (c in components) {
            val shortName = c.name.substringAfterLast('.')
            if (c.hasIntentFilter && c.exported == null) {
                out += ManifestAuditFindingUi(
                    severity = if (enforceApi31) AuditSeverityUi.ERROR else AuditSeverityUi.WARNING,
                    title = "Missing android:exported on <${c.kind}>",
                    detail = "$shortName defines an <intent-filter> without android:exported, which fails installation on Android 12+ (API 31+).",
                    target = c.name,
                )
            }
            val isLauncher = "android.intent.action.MAIN" in c.intentActions
            if (c.exported == "true" && !isLauncher && c.permission.isNullOrBlank() && c.kind != "activity") {
                out += ManifestAuditFindingUi(
                    severity = AuditSeverityUi.WARNING,
                    title = "Exported <${c.kind}> without permission guard",
                    detail = "$shortName sets android:exported=\"true\" without android:permission, allowing any external app to invoke it.",
                    target = c.name,
                )
            }
        }

        if (usesCleartext) {
            out += ManifestAuditFindingUi(
                severity = AuditSeverityUi.WARNING,
                title = "Cleartext HTTP traffic enabled",
                detail = "android:usesCleartextTraffic=\"true\" exposes network requests to interception. Prefer HTTPS or domain-scoped network_security_config.",
            )
        }
        if (allowBackup == true) {
            out += ManifestAuditFindingUi(
                severity = AuditSeverityUi.INFO,
                title = "App data backup enabled",
                detail = "android:allowBackup=\"true\" backs up app preferences/databases to cloud/ADB unless dataExtractionRules restricts sensitive files.",
            )
        }
        val specialCount = permissions.count { it.protection == PermissionProtectionUi.SPECIAL }
        if (specialCount > 0) {
            out += ManifestAuditFindingUi(
                severity = AuditSeverityUi.WARNING,
                title = "$specialCount special-access permission(s) declared",
                detail = "Permissions like MANAGE_EXTERNAL_STORAGE / REQUEST_INSTALL_PACKAGES require Play Console policy justification.",
            )
        }
        val dangerousCount = permissions.count { it.protection == PermissionProtectionUi.DANGEROUS }
        if (dangerousCount > 0) {
            out += ManifestAuditFindingUi(
                severity = AuditSeverityUi.INFO,
                title = "$dangerousCount runtime dangerous permission(s)",
                detail = "Ensure runtime permission requests & rationale UI are handled gracefully for denied/revoked states.",
            )
        }
        return out
    }

    private fun buildPermissionOriginMap(primaryXml: String, sources: List<SourceInput>): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        // Lowest priority first so higher-priority contributor overwrites or clarifies origin cleanly.
        for (s in sources.reversed()) {
            for (perm in extractDeclaredPermissionNames(s.xml)) {
                map[perm] = s.label
            }
        }
        for (perm in extractDeclaredPermissionNames(primaryXml)) {
            map[perm] = "App manifest"
        }
        return map
    }

    private fun summarizeSource(label: String, kind: String, xml: String): ManifestSourceUi {
        val root = runCatching { parseXmlDom(xml)?.documentElement }.getOrNull()
        if (root == null) return ManifestSourceUi(label, kind, 0, 0)
        val perms = childElements(root, "uses-permission").size + childElements(root, "uses-permission-sdk-23").size
        val appEl = childElements(root, "application").firstOrNull()
        val comps = if (appEl != null) {
            listOf("activity", "activity-alias", "service", "receiver", "provider").sumOf { childElements(appEl, it).size }
        } else 0
        return ManifestSourceUi(label, kind, perms, comps)
    }

    private fun extractDeclaredPermissionNames(xml: String): List<String> {
        val root = runCatching { parseXmlDom(xml)?.documentElement }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        for (tag in listOf("uses-permission", "uses-permission-sdk-23")) {
            for (el in childElements(root, tag)) {
                val n = androidAttr(el, "name")
                if (n.isNotBlank()) out += n
            }
        }
        return out
    }

    private fun classifyPermission(name: String): PermissionProtectionUi = when (name) {
        in DANGEROUS_PERMISSIONS -> PermissionProtectionUi.DANGEROUS
        in SPECIAL_PERMISSIONS -> PermissionProtectionUi.SPECIAL
        in SIGNATURE_PERMISSIONS -> PermissionProtectionUi.SIGNATURE
        else -> PermissionProtectionUi.NORMAL
    }

    private fun collectModuleDeps(module: Module, byId: Map<dev.ide.model.ModuleId, Module>): List<Module> {
        val seen = LinkedHashSet<dev.ide.model.ModuleId>()
        val result = ArrayList<Module>()
        fun dfs(cur: Module) {
            for (dep in cur.dependencies) {
                if (dep !is ModuleDependency) continue
                if (!dep.scope.onCompile && !dep.scope.onRuntime) continue
                val target = byId[dep.target] ?: continue
                if (seen.add(target.id)) {
                    result += target
                    dfs(target)
                }
            }
        }
        dfs(module)
        return result
    }

    private fun parseXmlDom(xml: String) =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(StandardCharsets.UTF_8)))

    private fun childElements(parent: Element, localName: String): List<Element> {
        val list = parent.childNodes
        val out = ArrayList<Element>()
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n.nodeType == Node.ELEMENT_NODE && n is Element) {
                if (n.localName == localName || n.tagName == localName) out += n
            }
        }
        return out
    }

    private fun androidAttr(el: Element, localName: String): String {
        val nsVal = el.getAttributeNS(ManifestMerger.ANDROID_NS, localName)
        if (nsVal.isNotBlank()) return nsVal
        return el.getAttribute("android:$localName")
    }

    private fun ManifestMerger.Message.toUi(): ManifestDiagnosticUi = ManifestDiagnosticUi(
        severity = when (severity) {
            ManifestMerger.Severity.ERROR -> AuditSeverityUi.ERROR
            ManifestMerger.Severity.WARNING -> AuditSeverityUi.WARNING
            ManifestMerger.Severity.INFO -> AuditSeverityUi.INFO
        },
        message = text,
    )
}
