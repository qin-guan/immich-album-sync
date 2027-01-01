package sync

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class AlbumSyncTest {
    private val album = """{"id":"a","albumName":"Trip","shared":false,"hasSharedLink":false}"""
    private val photo = """{"id":"p","checksum":"qZk+NkcGgWq6PiVxeFDCbJzQ2J0=","originalFileName":"pic.jpg",
        "fileCreatedAt":"2025-01-01T00:00:00Z","fileModifiedAt":"2025-01-01T00:00:00Z","isTrashed":false}"""
    private val calls = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val url = "http://127.0.0.1:${server.address.port}"
    private val settings = Settings(Endpoint("$url/l", "l"), Endpoint("$url/r", "r"), false)
    private var right = "[]"
    private var rightAssets = ""
    private var original = "abc"
    private var leftAssets = photo
    private var duplicate = false

    init {
        server.createContext("/") { req ->
            val path = req.requestURI.path
            val call = "${req.requestMethod} $path"
            calls.add(call)
            val body = req.requestBody.reader().readText()
            val response = when {
                req.requestHeaders.getFirst("x-api-key") != path.substring(1, 2) -> "unauthorized"
                call == "GET /l/albums" -> "[$album]"
                call == "GET /r/albums" -> right
                call == "GET /l/albums/a" -> album.dropLast(1) + ""","assets":[$leftAssets]}"""
                call == "GET /r/albums/a" -> album.dropLast(1) + ""","assets":[$rightAssets]}"""
                call == "POST /r/albums" -> album.also { right = "[$album]" }
                path.endsWith("/bulk-upload-check") && duplicate ->
                    """{"results":[{"id":"p","action":"reject","reason":"duplicate","assetId":"local"}]}"""
                path.endsWith("/bulk-upload-check") -> """{"results":[{"id":"p","action":"accept"}]}"""
                path.endsWith("/original") -> original
                call == "POST /r/assets" && "pic.jpg" in body && "abc" in body ->
                    """{"id":"local","status":"created"}"""
                call.startsWith("PUT ") && body == """{"ids":["local"]}""" -> {
                    rightAssets = photo.replace("\"p\"", "\"local\"")
                    """[{"id":"local","success":true}]"""
                }
                else -> "unexpected"
            }.toByteArray()
            req.responseHeaders.add("Content-Type", "application/json")
            req.sendResponseHeaders(200, response.size.toLong())
            req.responseBody.use { it.write(response) }
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    fun createsUploadsThenConverges() {
        val sync = AlbumSync(settings)
        sync.poll()
        assertTrue(rightAssets.isNotEmpty())
        assertEquals(listOf("POST /r/albums", "POST /r/assets/bulk-upload-check",
            "POST /r/assets", "PUT /r/albums/a/assets"), calls.filterNot { it.startsWith("GET") })
        calls.clear()
        sync.poll()
        assertEquals(4, calls.size)
        assertTrue(calls.all { it.startsWith("GET") })
    }

    @Test
    fun reusesDestinationIdInReverse() {
        right = "[$album]"
        leftAssets = ""
        rightAssets = photo
        duplicate = true
        AlbumSync(settings).poll()
        assertEquals("PUT /l/albums/a/assets", calls.last())
        assertFalse(calls.any { it.endsWith("/original") })
    }

    @Test
    fun corruptedDownloadNeverUploaded() {
        right = "[$album]"
        original = "bad"
        AlbumSync(settings).poll()
        assertEquals("GET /l/assets/p/original", calls.last())
    }

    @Test
    fun dryRunAndConflictsNeverWrite() {
        AlbumSync(settings.copy(dryRun = true)).poll()
        assertTrue(calls.contains("GET /l/albums/a"))
        right = "[$album,$album]"
        AlbumSync(settings).poll()
        right = "[" + album.replace("false", "true") + "]"
        AlbumSync(settings).poll()
        assertTrue(calls.all { it.startsWith("GET") })
    }
    @Test
    fun mergesTwoSourcesIntoOneNewAlbumAndConvergesEverywhere() {
        val members = mutableMapOf("one" to mutableSetOf("x"), "two" to mutableSetOf("y"))
        val instances = listOf("one", "two", "three").map { node ->
            server.createContext("/$node/") { req ->
                val call = req.requestMethod + " " + req.requestURI.path.removePrefix("/$node")
                calls.add(call)
                val body = req.requestBody.reader().readText()
                val response = when (call) {
                    "GET /albums" -> if (node in members) "[$album]" else "[]"
                    "GET /albums/a" -> {
                        val photos = members.getValue(node).joinToString { checksum ->
                            photo.replace("qZk+NkcGgWq6PiVxeFDCbJzQ2J0=", checksum)
                                .replace("\"p\"", "\"$node-$checksum\"")
                        }
                        album.dropLast(1) + ""","assets":[$photos]}"""
                    }
                    "POST /albums" -> album.also { members[node] = mutableSetOf() }
                    "POST /assets/bulk-upload-check" -> {
                        val checksum = if ("\"x\"" in body) "x" else "y"
                        val source = if (checksum == "x") "one" else "two"
                        """{"results":[{"id":"$source-$checksum","action":"reject",
                            "reason":"duplicate","assetId":"$node-$checksum"}]}"""
                    }
                    "PUT /albums/a/assets" -> {
                        val checksum = listOf("x", "y").single { "$node-$it" in body }
                        members.getValue(node).add(checksum)
                        """[{"id":"$node-$checksum","success":true}]"""
                    }
                    else -> "unexpected"
                }.toByteArray()
                req.responseHeaders.add("Content-Type", "application/json")
                req.sendResponseHeaders(200, response.size.toLong())
                req.responseBody.use { it.write(response) }
            }
            Endpoint("$url/$node", node)
        }
        val sync = AlbumSync(Settings(null, null, instances = instances, dryRun = false))
        sync.poll()
        assertEquals(3, members.size)
        members.values.forEach { assertEquals(setOf("x", "y"), it) }
        assertEquals(1, calls.count { it == "POST /albums" })
        calls.clear()
        sync.poll()
        assertEquals(6, calls.size)
        assertTrue(calls.all { it.startsWith("GET") })
    }

    @Test
    fun rejectsIncompleteOrMixedGroups() {
        val endpoint = Endpoint(url, "key")
        assertThrows(IllegalArgumentException::class.java) { Settings(null, null, instances = listOf(endpoint)) }
        assertThrows(IllegalArgumentException::class.java) { settings.copy(instances = listOf(endpoint)) }
    }
}
