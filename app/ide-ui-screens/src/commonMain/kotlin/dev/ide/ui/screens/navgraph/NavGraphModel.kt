package dev.ide.ui.screens.navgraph

import kotlin.math.max

/** Kinds of Jetpack Navigation XML destinations supported by the visual graph editor. */
enum class NavDestinationKind(val tagName: String, val badge: String) {
    FRAGMENT("fragment", "Fragment"),
    ACTIVITY("activity", "Activity"),
    DIALOG("dialog", "Dialog"),
    NAVIGATION("navigation", "Nested Graph"),
    INCLUDE("include", "Include"),
}

data class NavArgumentModel(
    val name: String,
    val argType: String = "string",
    val defaultValue: String = "",
    val nullable: Boolean = false,
)

data class NavDeepLinkModel(
    val id: String = "",
    val uri: String,
)

data class NavActionModel(
    val id: String,
    val sourceId: String,
    val destinationId: String,
    val popUpTo: String = "",
    val popUpToInclusive: Boolean = false,
    val launchSingleTop: Boolean = false,
)

data class NavDestinationModel(
    val id: String,
    val kind: NavDestinationKind,
    val nameAttr: String = "",
    val label: String = "",
    val layout: String = "",
    val startDestination: String = "",
    val graphRef: String = "",
    val x: Float = 0f,
    val y: Float = 0f,
    val arguments: List<NavArgumentModel> = emptyList(),
    val deepLinks: List<NavDeepLinkModel> = emptyList(),
    val actions: List<NavActionModel> = emptyList(),
)

data class NavGraphDocument(
    val graphId: String = "nav_graph",
    val startDestination: String = "",
    val destinations: List<NavDestinationModel> = emptyList(),
    val globalActions: List<NavActionModel> = emptyList(),
    val parseErrors: List<String> = emptyList(),
)

/**
 * Pure multiplatform Jetpack Navigation XML (`res/navigation/<name>.xml`) codec and graph mutator.
 * Parses `<navigation>`, `<fragment>`, `<activity>`, `<dialog>`, `<include>`, `<action>`, `<argument>`,
 * and `<deepLink>`, computes clean default coordinates when absent, and serializes back to formatted AndroidX XML.
 */
object NavGraphCodec {

    fun isNavigationXmlFile(path: String): Boolean {
        val norm = path.replace('\\', '/')
        if (!norm.endsWith(".xml")) return false
        val folder = norm.substringBeforeLast('/').substringAfterLast('/')
        return (folder == "navigation" || folder.startsWith("navigation-")) && norm.contains("/res/")
    }

    fun parse(xml: String): NavGraphDocument {
        val trimmed = xml.trim()
        if (trimmed.isEmpty()) return NavGraphDocument()
        val pos = IntArray(1)
        val elements = ArrayList<XmlElement>()
        while (pos[0] < trimmed.length) {
            skipWhitespaceAndComments(trimmed, pos)
            if (pos[0] >= trimmed.length) break
            if (trimmed[pos[0]] == '<') {
                if (trimmed.startsWith("<?", pos[0])) {
                    val end = trimmed.indexOf("?>", pos[0])
                    pos[0] = if (end >= 0) end + 2 else trimmed.length
                } else {
                    val el = parseElement(trimmed, pos) ?: break
                    elements += el
                }
            } else {
                pos[0]++
            }
        }
        val root = elements.firstOrNull { it.tag.substringAfter(':') == "navigation" }
            ?: return NavGraphDocument(parseErrors = listOf("Root <navigation> element not found in XML."))

        val graphId = cleanRefId(root.attrs["android:id"]).ifEmpty { "nav_graph" }
        val startDest = cleanRefId(root.attrs["app:startDestination"])
        val destinations = ArrayList<NavDestinationModel>()
        val globalActions = ArrayList<NavActionModel>()

        for (child in root.children) {
            val tag = child.tag.substringAfter(':')
            if (tag == "action") {
                parseAction(child, graphId)?.let { globalActions += it }
                continue
            }
            val kind = NavDestinationKind.entries.firstOrNull { it.tagName == tag } ?: continue
            val destId = if (kind == NavDestinationKind.INCLUDE) {
                cleanRefId(child.attrs["app:graph"]).ifEmpty { "included_${destinations.size + 1}" }
            } else {
                cleanRefId(child.attrs["android:id"]).ifEmpty { "${tag}_${destinations.size + 1}" }
            }
            val x = child.attrs["tools:layoutEditorX"]?.toFloatOrNull() ?: Float.NaN
            val y = child.attrs["tools:layoutEditorY"]?.toFloatOrNull() ?: Float.NaN
            val args = ArrayList<NavArgumentModel>()
            val links = ArrayList<NavDeepLinkModel>()
            val actions = ArrayList<NavActionModel>()
            for (sub in child.children) {
                when (sub.tag.substringAfter(':')) {
                    "action" -> parseAction(sub, destId)?.let { actions += it }
                    "argument" -> {
                        val name = sub.attrs["android:name"].orEmpty()
                        if (name.isNotBlank()) {
                            args += NavArgumentModel(
                                name = name,
                                argType = sub.attrs["app:argType"] ?: "string",
                                defaultValue = sub.attrs["android:defaultValue"].orEmpty(),
                                nullable = sub.attrs["app:nullable"].equals("true", ignoreCase = true),
                            )
                        }
                    }
                    "deepLink" -> {
                        val uri = sub.attrs["app:uri"].orEmpty()
                        if (uri.isNotBlank()) {
                            links += NavDeepLinkModel(
                                id = cleanRefId(sub.attrs["android:id"]),
                                uri = uri,
                            )
                        }
                    }
                }
            }
            destinations += NavDestinationModel(
                id = destId,
                kind = kind,
                nameAttr = child.attrs["android:name"].orEmpty(),
                label = child.attrs["android:label"].orEmpty(),
                layout = child.attrs["tools:layout"].orEmpty(),
                startDestination = cleanRefId(child.attrs["app:startDestination"]),
                graphRef = child.attrs["app:graph"].orEmpty(),
                x = x,
                y = y,
                arguments = args,
                deepLinks = links,
                actions = actions,
            )
        }

        val placed = assignMissingCoordinates(destinations, startDest)
        return NavGraphDocument(
            graphId = graphId,
            startDestination = startDest.ifEmpty { placed.firstOrNull()?.id.orEmpty() },
            destinations = placed,
            globalActions = globalActions,
        )
    }

    fun serialize(doc: NavGraphDocument): String {
        val sb = StringBuilder(1024)
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        sb.append("<navigation xmlns:android=\"http://schemas.android.com/apk/res/android\"\n")
        sb.append("    xmlns:app=\"http://schemas.android.com/apk/res-auto\"\n")
        sb.append("    xmlns:tools=\"http://schemas.android.com/tools\"\n")
        sb.append("    android:id=\"@+id/${escapeXml(doc.graphId.ifBlank { "nav_graph" })}\"")
        if (doc.startDestination.isNotBlank()) {
            sb.append("\n    app:startDestination=\"@id/${escapeXml(cleanRefId(doc.startDestination))}\"")
        }
        sb.append(">\n")

        for (ga in doc.globalActions) {
            appendAction(sb, "    ", ga)
        }

        for (d in doc.destinations) {
            sb.append('\n')
            sb.append("    <${d.kind.tagName}")
            if (d.kind == NavDestinationKind.INCLUDE) {
                sb.append("\n        app:graph=\"${escapeXml(d.graphRef.ifBlank { "@navigation/${d.id}" })}\"")
            } else {
                sb.append("\n        android:id=\"@+id/${escapeXml(cleanRefId(d.id))}\"")
            }
            if (d.nameAttr.isNotBlank()) sb.append("\n        android:name=\"${escapeXml(d.nameAttr)}\"")
            if (d.label.isNotBlank()) sb.append("\n        android:label=\"${escapeXml(d.label)}\"")
            if (d.layout.isNotBlank()) sb.append("\n        tools:layout=\"${escapeXml(d.layout)}\"")
            if (d.startDestination.isNotBlank() && d.kind == NavDestinationKind.NAVIGATION) {
                sb.append("\n        app:startDestination=\"@id/${escapeXml(cleanRefId(d.startDestination))}\"")
            }
            if (!d.x.isNaN() && !d.y.isNaN()) {
                sb.append("\n        tools:layoutEditorX=\"${d.x.toInt()}\"")
                sb.append("\n        tools:layoutEditorY=\"${d.y.toInt()}\"")
            }

            if (d.arguments.isEmpty() && d.deepLinks.isEmpty() && d.actions.isEmpty()) {
                sb.append(" />\n")
            } else {
                sb.append(">\n")
                for (arg in d.arguments) {
                    sb.append("        <argument")
                    sb.append("\n            android:name=\"${escapeXml(arg.name)}\"")
                    if (arg.argType.isNotBlank()) sb.append("\n            app:argType=\"${escapeXml(arg.argType)}\"")
                    if (arg.defaultValue.isNotBlank()) sb.append("\n            android:defaultValue=\"${escapeXml(arg.defaultValue)}\"")
                    if (arg.nullable) sb.append("\n            app:nullable=\"true\"")
                    sb.append(" />\n")
                }
                for (dl in d.deepLinks) {
                    sb.append("        <deepLink")
                    if (dl.id.isNotBlank()) sb.append("\n            android:id=\"@+id/${escapeXml(dl.id)}\"")
                    sb.append("\n            app:uri=\"${escapeXml(dl.uri)}\" />\n")
                }
                for (act in d.actions) {
                    appendAction(sb, "        ", act)
                }
                sb.append("    </${d.kind.tagName}>\n")
            }
        }
        sb.append("</navigation>\n")
        return sb.toString()
    }

    fun autoLayout(doc: NavGraphDocument): NavGraphDocument {
        val cleared = doc.destinations.map { it.copy(x = Float.NaN, y = Float.NaN) }
        return doc.copy(destinations = assignMissingCoordinates(cleared, doc.startDestination))
    }

    fun addDestination(doc: NavGraphDocument, kind: NavDestinationKind, id: String, className: String = "", layout: String = ""): NavGraphDocument {
        val baseId = cleanRefId(id).ifBlank { kind.tagName }
        var candidate = baseId
        var idx = 2
        val existing = doc.destinations.map { it.id }.toSet()
        while (candidate in existing) {
            candidate = "${baseId}_$idx"
            idx++
        }
        val maxX = doc.destinations.maxOfOrNull { it.x } ?: 40f
        val newY = (doc.destinations.lastOrNull()?.y ?: 60f)
        val node = NavDestinationModel(
            id = candidate,
            kind = kind,
            nameAttr = className,
            label = candidate.replace('_', ' '),
            layout = layout,
            x = if (doc.destinations.isEmpty()) 60f else maxX + 280f,
            y = if (doc.destinations.isEmpty()) 80f else newY,
        )
        return doc.copy(
            startDestination = doc.startDestination.ifBlank { candidate },
            destinations = doc.destinations + node,
        )
    }

    fun addAction(doc: NavGraphDocument, sourceId: String, targetId: String): NavGraphDocument {
        val src = cleanRefId(sourceId)
        val dst = cleanRefId(targetId)
        if (src.isBlank() || dst.isBlank()) return doc
        val existingIds = (doc.destinations.flatMap { it.actions } + doc.globalActions).map { it.id }.toSet()
        var candidate = "action_${src}_to_$dst"
        var idx = 2
        while (candidate in existingIds) {
            candidate = "action_${src}_to_${dst}_$idx"
            idx++
        }
        val act = NavActionModel(id = candidate, sourceId = src, destinationId = dst)
        return doc.copy(
            destinations = doc.destinations.map { d ->
                if (d.id == src) d.copy(actions = d.actions + act) else d
            },
        )
    }

    fun removeDestination(doc: NavGraphDocument, destId: String): NavGraphDocument {
        val target = cleanRefId(destId)
        val remaining = doc.destinations
            .filterNot { it.id == target }
            .map { d -> d.copy(actions = d.actions.filterNot { it.destinationId == target }) }
        val nextStart = if (doc.startDestination == target) remaining.firstOrNull()?.id.orEmpty() else doc.startDestination
        return doc.copy(startDestination = nextStart, destinations = remaining)
    }

    fun removeAction(doc: NavGraphDocument, actionId: String): NavGraphDocument =
        doc.copy(
            destinations = doc.destinations.map { d -> d.copy(actions = d.actions.filterNot { it.id == actionId }) },
            globalActions = doc.globalActions.filterNot { it.id == actionId },
        )

    private fun assignMissingCoordinates(list: List<NavDestinationModel>, startId: String): List<NavDestinationModel> {
        if (list.isEmpty()) return emptyList()
        if (list.none { it.x.isNaN() || it.y.isNaN() }) return list

        val byId = list.associateBy { it.id }
        val level = LinkedHashMap<String, Int>()
        val queue = ArrayDeque<String>()
        val first = startId.takeIf { it in byId } ?: list.first().id
        level[first] = 0
        queue.addLast(first)

        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val d = byId[cur] ?: continue
            val nextLvl = (level[cur] ?: 0) + 1
            for (act in d.actions) {
                val target = act.destinationId
                if (target in byId && target !in level) {
                    level[target] = nextLvl
                    queue.addLast(target)
                }
            }
        }
        var orphanLvl = (level.values.maxOrNull() ?: 0) + 1
        for (d in list) {
            if (d.id !in level) {
                level[d.id] = orphanLvl++
            }
        }

        val perColCount = HashMap<Int, Int>()
        return list.map { d ->
            if (!d.x.isNaN() && !d.y.isNaN()) return@map d
            val col = level[d.id] ?: 0
            val row = perColCount[col] ?: 0
            perColCount[col] = row + 1
            d.copy(
                x = 60f + col * 290f,
                y = 60f + row * 190f,
            )
        }
    }

    private fun parseAction(el: XmlElement, sourceId: String): NavActionModel? {
        val dst = cleanRefId(el.attrs["app:destination"])
        val pop = cleanRefId(el.attrs["app:popUpTo"])
        if (dst.isEmpty() && pop.isEmpty()) return null
        val id = cleanRefId(el.attrs["android:id"]).ifEmpty { "action_${sourceId}_to_${dst.ifEmpty { pop }}" }
        return NavActionModel(
            id = id,
            sourceId = sourceId,
            destinationId = dst,
            popUpTo = pop,
            popUpToInclusive = el.attrs["app:popUpToInclusive"].equals("true", ignoreCase = true),
            launchSingleTop = el.attrs["app:launchSingleTop"].equals("true", ignoreCase = true),
        )
    }

    private fun appendAction(sb: StringBuilder, indent: String, act: NavActionModel) {
        sb.append("$indent<action\n")
        sb.append("$indent    android:id=\"@+id/${escapeXml(cleanRefId(act.id))}\"")
        if (act.destinationId.isNotBlank()) {
            sb.append("\n$indent    app:destination=\"@id/${escapeXml(cleanRefId(act.destinationId))}\"")
        }
        if (act.popUpTo.isNotBlank()) {
            sb.append("\n$indent    app:popUpTo=\"@id/${escapeXml(cleanRefId(act.popUpTo))}\"")
        }
        if (act.popUpToInclusive) {
            sb.append("\n$indent    app:popUpToInclusive=\"true\"")
        }
        if (act.launchSingleTop) {
            sb.append("\n$indent    app:launchSingleTop=\"true\"")
        }
        sb.append(" />\n")
    }

    internal fun cleanRefId(raw: String?): String =
        raw?.trim()?.substringAfter('/')?.trim().orEmpty()

    private class XmlElement(
        val tag: String,
        val attrs: Map<String, String>,
        val children: List<XmlElement>,
    )

    private fun skipWhitespaceAndComments(s: String, pos: IntArray) {
        while (pos[0] < s.length) {
            val c = s[pos[0]]
            if (c.isWhitespace()) {
                pos[0]++
            } else if (s.startsWith("<!--", pos[0])) {
                val end = s.indexOf("-->", pos[0] + 4)
                pos[0] = if (end >= 0) end + 3 else s.length
            } else {
                break
            }
        }
    }

    private fun parseElement(s: String, pos: IntArray): XmlElement? {
        if (pos[0] >= s.length || s[pos[0]] != '<') return null
        if (s.startsWith("</", pos[0])) return null
        pos[0]++ // skip '<'
        val tagStart = pos[0]
        while (pos[0] < s.length && !s[pos[0]].isWhitespace() && s[pos[0]] != '>' && s[pos[0]] != '/') {
            pos[0]++
        }
        val tag = s.substring(tagStart, pos[0])
        val attrs = LinkedHashMap<String, String>()
        var selfClosing = false
        while (pos[0] < s.length) {
            while (pos[0] < s.length && s[pos[0]].isWhitespace()) pos[0]++
            if (pos[0] >= s.length) break
            if (s.startsWith("/>", pos[0])) {
                selfClosing = true
                pos[0] += 2
                break
            }
            if (s[pos[0]] == '>') {
                pos[0]++
                break
            }
            val keyStart = pos[0]
            while (pos[0] < s.length && s[pos[0]] != '=' && !s[pos[0]].isWhitespace() && s[pos[0]] != '>') {
                pos[0]++
            }
            val key = s.substring(keyStart, pos[0]).trim()
            while (pos[0] < s.length && (s[pos[0]].isWhitespace() || s[pos[0]] == '=')) pos[0]++
            if (pos[0] < s.length && (s[pos[0]] == '"' || s[pos[0]] == '\'')) {
                val q = s[pos[0]]
                pos[0]++
                val vStart = pos[0]
                while (pos[0] < s.length && s[pos[0]] != q) pos[0]++
                val valText = unescapeXml(s.substring(vStart, pos[0]))
                if (pos[0] < s.length) pos[0]++
                if (key.isNotEmpty()) attrs[key] = valText
            } else if (key.isEmpty() && pos[0] < s.length && s[pos[0]] != '>' && s[pos[0]] != '/') {
                pos[0]++
            }
        }
        val children = ArrayList<XmlElement>()
        if (!selfClosing) {
            while (pos[0] < s.length) {
                skipWhitespaceAndComments(s, pos)
                if (pos[0] >= s.length) break
                if (s.startsWith("</", pos[0])) {
                    val closeEnd = s.indexOf('>', pos[0])
                    pos[0] = if (closeEnd >= 0) closeEnd + 1 else s.length
                    break
                }
                if (s[pos[0]] == '<') {
                    val child = parseElement(s, pos) ?: break
                    children += child
                } else {
                    pos[0]++
                }
            }
        }
        return XmlElement(tag, attrs, children)
    }

    private fun escapeXml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun unescapeXml(s: String): String =
        s.replace("&quot;", "\"").replace("&gt;", ">").replace("&lt;", "<").replace("&amp;", "&")
}
