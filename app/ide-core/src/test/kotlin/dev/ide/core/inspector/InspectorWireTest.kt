package dev.ide.core.inspector

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class InspectorWireTest {

    @Test
    fun parsesOverviewDatabasesSqlPrefsLayoutAndNetwork() {
        val overview = InspectorWire.parseOverview(
            """{"packageName":"com.acme.demo","pid":4210,"activityName":"MainActivity","heapUsedMb":48,"heapMaxMb":256,"threads":["main (RUNNABLE)","OkHttp Dispatcher (WAITING)"]}"""
        )
        assertEquals("com.acme.demo", overview.packageName)
        assertEquals(4210, overview.pid)
        assertEquals("MainActivity", overview.activityName)
        assertEquals(2, overview.threads.size)

        val dbs = InspectorWire.parseDatabases(
            """{"databases":[{"name":"app.db","sizeBytes":32768,"tables":[{"name":"notes","rowCount":4,"sql":"CREATE TABLE notes(id INTEGER PRIMARY KEY, title TEXT)"}]}]}"""
        )
        assertEquals(1, dbs.size)
        assertEquals("notes", dbs[0].tables[0].name)
        assertEquals(4, dbs[0].tables[0].rowCount)

        val sqlRes = InspectorWire.parseSqlResult(
            """{"columns":["id","title"],"rows":[["1","Buy milk"],["2","Debug app"]],"rowCount":2,"durationMs":3}"""
        )
        assertEquals(listOf("id", "title"), sqlRes.columns)
        assertEquals(2, sqlRes.rows.size)
        assertEquals("Debug app", sqlRes.rows[1][1])

        val prefs = InspectorWire.parseSharedPrefs(
            """{"files":[{"name":"user_prefs","entries":[{"key":"dark_mode","type":"BOOLEAN","value":"true"}]}]}"""
        )
        assertEquals("user_prefs", prefs[0].name)
        assertEquals("dark_mode", prefs[0].entries[0].key)

        val layout = InspectorWire.parseLayoutSnapshot(
            """{"activityName":"MainActivity","screenWidth":1080,"screenHeight":2400,"root":{"id":"0","cls":"FrameLayout","viewId":"content","l":0,"t":0,"r":1080,"b":2400,"vis":"VISIBLE","clickable":false,"enabled":true,"alpha":1.0,"pad":[0,0,0,0],"ch":[{"id":"0.0","cls":"TextView","viewId":"titleText","l":40,"t":120,"r":540,"b":200,"vis":"VISIBLE","text":"Hello","clickable":true,"enabled":true,"alpha":1.0,"pad":[8,8,8,8],"ch":[]}]}}"""
        )
        val root = assertNotNull(layout.root)
        assertEquals(1, root.children.size)
        assertEquals("Hello", root.children[0].text)
        assertTrue(root.children[0].clickable)

        val net = InspectorWire.parseNetworkLogs(
            """{"requests":[{"id":1,"ts":1700000000000,"method":"GET","url":"https://api.example.com/v1/users","status":200,"durationMs":84,"reqHeaders":"Accept: application/json","resHeaders":"Content-Type: application/json","reqBody":"","resBody":"[{\"id\":1}]","source":"HttpURLConnection"}]}"""
        )
        assertEquals(1, net.size)
        assertEquals(200, net[0].statusCode)
        assertEquals("GET", net[0].method)
    }

    @Test
    fun parsesComposeSemanticsLayoutNodes() {
        val layout = InspectorWire.parseLayoutSnapshot(
            """{"activityName":"MainActivity","screenWidth":1080,"screenHeight":2400,"root":{"id":"0","cls":"AndroidComposeView","l":0,"t":0,"r":1080,"b":2400,"vis":"VISIBLE","clickable":false,"enabled":true,"alpha":1.0,"pad":[0,0,0,0],"ch":[{"id":"0.c0","cls":"Compose:Button","viewId":"submit_btn","l":100,"t":400,"r":500,"b":520,"vis":"VISIBLE","text":"Save","desc":"Save note","clickable":true,"enabled":true,"isCompose":true,"semantics":"Selected=true","alpha":1.0,"pad":[0,0,0,0],"ch":[]}]}}"""
        )
        val root = assertNotNull(layout.root)
        val composeNode = root.children.single()
        assertTrue(composeNode.isCompose)
        assertEquals("Compose:Button", composeNode.className)
        assertEquals("submit_btn", composeNode.viewId)
        assertEquals("Save", composeNode.text)
        assertEquals("Save note", composeNode.contentDesc)
        assertEquals("Selected=true", composeNode.semantics)
        assertTrue(composeNode.clickable)
    }

    @Test
    fun parsesSoftDebugStatePayload() {
        val sd = InspectorWire.parseSoftDebugState(
            """{"enabled":true,"paused":true,"file":"MainActivity.kt","line":42,"thread":"main","breakpointCount":3,"locals":{"count":"7","label":"hello"},"frames":["MainActivity.onCreate(MainActivity.kt:42)"]}"""
        )
        assertTrue(sd.enabled)
        assertTrue(sd.paused)
        assertEquals("MainActivity.kt", sd.file)
        assertEquals(42, sd.line)
        assertEquals("main", sd.thread)
        assertEquals(3, sd.breakpointCount)
        assertEquals("7", sd.locals["count"])
        assertEquals("hello", sd.locals["label"])
        assertEquals(1, sd.frames.size)
    }
}
