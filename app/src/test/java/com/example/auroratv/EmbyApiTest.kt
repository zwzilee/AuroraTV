package com.example.auroratv

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbyApiTest {
    @Test fun emptyPassword_pathPrefix_authHeaderAndRelativePlaybackUrl() {
        ServerSocket(0, 3, InetAddress.getByName("127.0.0.1")).use { server ->
            val requests = CopyOnWriteArrayList<CapturedRequest>()
            server.soTimeout = 5_000
            val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "emby-fixture").apply { isDaemon = true } }
            val done = worker.submit {
                repeat(3) {
                    server.accept().use { socket ->
                        requests += readRequest(socket)
                        val request = requests.last()
                        val response = when {
                            request.path == "/69/Users/AuthenticateByName" ->
                                """{"AccessToken":"test-auth-value","User":{"Id":"user-1","Name":"Fixture User"}}"""
                            request.path == "/69/Users/user-1/Views" ->
                                """{"Items":[{"Id":"library-1","Name":"Fixture Library","CollectionType":"movies"}]}"""
                            request.path == "/69/Items/item-1/PlaybackInfo" ->
                                """{"MediaSources":[{"Id":"source-1","DirectStreamUrl":"/Videos/item-1/stream?static=true"}]}"""
                            else -> error("Unexpected request path: ${request.path}")
                        }
                        writeResponse(socket, response)
                    }
                }
            }

            val api = EmbyApi("http://127.0.0.1:${server.localPort}/69").apply {
                authenticate("fixture-user", "")
            }
            assertEquals("test-auth-value", api.accessToken)
            val libraries = api.libraries()
            assertEquals("library-1", libraries.single().id)
            val item = EmbyApi.MediaItem("item-1", "Fixture Item", "Movie", "", null, null, null)
            val playback = api.playbackUrl(item)
            done.get(5, TimeUnit.SECONDS)
            worker.shutdownNow()

            assertEquals(3, requests.size)
            assertEquals(listOf("POST", "GET", "POST"), requests.map { it.method })
            val auth = requests[0]
            assertEquals("/69/Users/AuthenticateByName", auth.path)
            assertTrue(auth.body.contains("\"Username\":\"fixture-user\""))
            assertTrue(auth.body.contains("\"Pw\":\"\""))
            assertEquals("/69/Users/user-1/Views", requests[1].path)
            assertEquals("test-auth-value", requests[1].headers["x-emby-token"])
            assertEquals("/69/Items/item-1/PlaybackInfo", requests[2].path)
            assertEquals("test-auth-value", requests[2].headers["x-emby-token"])
            assertTrue(requests[2].body.contains("\"UserId\":\"user-1\""))
            assertTrue(requests[2].body.contains("40000000"))
            assertTrue(playback.startsWith("http://127.0.0.1:${server.localPort}/69/Videos/item-1/stream?static=true&"))
            assertTrue(playback.contains("api_key=test-auth-value"))
            assertTrue(playback.contains("MediaSourceId=source-1"))
        }
    }

    @Test fun tvResumeDetailsAndSeasonEndpointsPreserveMetadata() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val requests = CopyOnWriteArrayList<CapturedRequest>()
            server.soTimeout = 5_000
            val worker = Executors.newSingleThreadExecutor()
            val itemJson = """{"Id":"show-1","Name":"Synthetic Show","Type":"Series","Overview":"Fixture overview","ProductionYear":2024,"CommunityRating":8.4,"Genres":["Drama"],"UserData":{"PlaybackPositionTicks":123000000},"ImageTags":{"Primary":"poster-tag"},"BackdropImageTags":["backdrop-tag"]}"""
            val done = worker.submit {
                repeat(4) {
                    server.accept().use { socket ->
                        val req = readRequest(socket)
                        requests += req
                        val response = when {
                            req.path.startsWith("/69/Users/user-1/Items/Resume?") -> "{\"Items\":[$itemJson]}"
                            req.path.startsWith("/69/Users/user-1/Items/show-1?") -> itemJson
                            req.path.startsWith("/69/Shows/show-1/Seasons?") -> """{"Items":[{"Id":"season-2","Name":"Season 2","Type":"Season","IndexNumber":2}]}"""
                            req.path.startsWith("/69/Shows/show-1/Episodes?") -> """{"Items":[{"Id":"episode-1","Name":"Pilot","Type":"Episode","SeriesName":"Synthetic Show","IndexNumber":1,"ParentIndexNumber":2}]}"""
                            else -> error("Unexpected TV endpoint")
                        }
                        writeResponse(socket, response)
                    }
                }
            }
            try {
                val api = EmbyApi("http://127.0.0.1:${server.localPort}/69").apply { userId = "user-1"; accessToken = "fixture-only" }
                val resume = api.resumeItems().single()
                assertEquals(2024, resume.productionYear)
                assertEquals(8.4, resume.communityRating!!, 0.001)
                assertEquals(listOf("Drama"), resume.genres)
                assertEquals(123000000L, resume.playbackPositionTicks)
                assertEquals("backdrop-tag", resume.backdropTag)
                assertEquals("Synthetic Show", api.itemDetails("show-1").name)
                val season = api.seasons("show-1").single()
                assertEquals("season-2", season.id)
                val episode = api.episodes("show-1", season.id).single()
                assertEquals(2, episode.parentIndexNumber)
                assertEquals(1, episode.indexNumber)
                done.get(5, TimeUnit.SECONDS)
                assertTrue(requests.last().path.contains("SeasonId=season-2"))
                assertTrue(requests.last().path.contains("UserId=user-1"))
                assertTrue(requests.all { it.headers["x-emby-token"] == "fixture-only" })
                assertTrue(api.imageUrl(resume.id, resume.backdropTag, 1440, "Backdrop")!!.contains("/Images/Backdrop?maxWidth=1440"))
            } finally { worker.shutdownNow() }
        }
    }

    private data class CapturedRequest(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    private fun readRequest(socket: Socket): CapturedRequest {
        socket.soTimeout = 5_000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))
        val first = reader.readLine() ?: error("Missing HTTP request line")
        val path = first.split(' ').getOrNull(1) ?: error("Invalid HTTP request line: $first")
        val headers = linkedMapOf<String, String>()
        while (true) {
            val line = reader.readLine() ?: error("Unexpected end of headers")
            if (line.isEmpty()) break
            val split = line.indexOf(':')
            if (split > 0) headers[line.substring(0, split).lowercase()] = line.substring(split + 1).trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val chars = CharArray(length)
        var read = 0
        while (read < length) {
            val count = reader.read(chars, read, length - read)
            if (count < 0) error("Unexpected end of request body")
            read += count
        }
        return CapturedRequest(first.substringBefore(' '), path, headers, String(chars))
    }

    private fun writeResponse(socket: Socket, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val writer = OutputStreamWriter(socket.getOutputStream(), StandardCharsets.ISO_8859_1)
        writer.write("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
        writer.flush()
        socket.getOutputStream().write(bytes)
        socket.getOutputStream().flush()
    }
}
