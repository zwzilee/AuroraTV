package com.example.auroratv

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.UUID

private const val CLIENT_NAME = "Aurora TV"
private const val CLIENT_VERSION = "1.0.0"

class EmbyApi(private val rawServer: String) {
    private val server = rawServer.trim().trimEnd('/')
    private val deviceId = UUID.nameUUIDFromBytes("aurora-tv".toByteArray()).toString()
    var accessToken: String = ""
    var userId: String = ""
    var userName: String = ""

    data class Library(val id: String, val name: String, val collectionType: String?)
    data class MediaItem(
        val id: String,
        val name: String,
        val type: String,
        val overview: String,
        val imageTag: String?,
        val backdropTag: String?,
        val runTimeTicks: Long?
    )

    fun authenticate(username: String, password: String): String {
        val json = request("/Users/AuthenticateByName", "POST", JSONObject()
            .put("Username", username)
            .put("Pw", password)
            .toString())
        val root = JSONObject(json)
        accessToken = root.getString("AccessToken")
        userId = root.getJSONObject("User").getString("Id")
        userName = root.getJSONObject("User").optString("Name", username)
        return userName
    }

    fun libraries(): List<Library> {
        val root = JSONObject(request("/Users/$userId/Views"))
        val items = root.optJSONArray("Items") ?: JSONArray()
        return buildList {
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                add(Library(item.getString("Id"), item.optString("Name", "媒体库"), item.optString("CollectionType").takeIf { it.isNotBlank() }))
            }
        }
    }

    fun items(parentId: String? = null): List<MediaItem> {
        val query = linkedMapOf(
            "IncludeItemTypes" to "Movie,Series,Episode,Video",
            "Recursive" to "true",
            "Fields" to "Overview,ImageTags,BackdropImageTags,RunTimeTicks,MediaSources",
            "Limit" to "60",
            "SortBy" to "DateCreated,SortName",
            "SortOrder" to "Descending"
        )
        if (parentId != null) query["ParentId"] = parentId
        val encoded = query.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        val root = JSONObject(request("/Users/$userId/Items?$encoded"))
        val array = root.optJSONArray("Items") ?: JSONArray()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val imageTags = item.optJSONObject("ImageTags")
                val backdrop = item.optJSONArray("BackdropImageTags")
                add(MediaItem(
                    id = item.getString("Id"),
                    name = item.optString("Name", "未命名"),
                    type = item.optString("Type", "Video"),
                    overview = item.optString("Overview", ""),
                    imageTag = imageTags?.optString("Primary")?.takeIf { it.isNotBlank() },
                    backdropTag = backdrop?.optString(0)?.takeIf { it.isNotBlank() },
                    runTimeTicks = if (item.has("RunTimeTicks")) item.optLong("RunTimeTicks") else null
                ))
            }
        }
    }

    fun playbackUrl(item: MediaItem): String {
        val body = JSONObject().put("UserId", userId).put("MaxStreamingBitrate", 40_000_000)
        val root = JSONObject(request("/Items/${item.id}/PlaybackInfo", "POST", body.toString()))
        val sources = root.optJSONArray("MediaSources")
        val source = sources?.optJSONObject(0)
        val sourceId = source?.optString("Id")?.takeIf { it.isNotBlank() } ?: item.id
        val direct = source?.optString("DirectStreamUrl")?.takeIf { it.isNotBlank() }
        val transcoding = source?.optString("TranscodingUrl")?.takeIf { it.isNotBlank() }
        val path = source?.optString("Path")?.takeIf { it.startsWith("http") }
        val rawUrl = direct ?: path ?: transcoding ?: "$server/Videos/${item.id}/stream?Static=true"
        val baseUrl = if (rawUrl.startsWith("/")) "$server$rawUrl" else rawUrl
        val separator = if (baseUrl.contains('?')) '&' else '?'
        return "$baseUrl${separator}api_key=${enc(accessToken)}&MediaSourceId=${enc(sourceId)}"
    }

    fun imageUrl(itemId: String, tag: String?, width: Int = 360): String? {
        if (tag.isNullOrBlank()) return null
        return "$server/Items/$itemId/Images/Primary?maxWidth=$width&tag=${enc(tag)}&api_key=${enc(accessToken)}"
    }

    fun imageBytes(url: String): ByteArray = requestBytes(url)

    private fun request(path: String, method: String = "GET", body: String? = null): String {
        return requestBytes("$server$path", method, body).toString(StandardCharsets.UTF_8)
    }

    private fun requestBytes(url: String, method: String = "GET", body: String? = null): ByteArray {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 20_000
            doInput = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Emby-Authorization", authHeader())
            if (accessToken.isNotBlank()) setRequestProperty("X-Emby-Token", accessToken)
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val payload = stream?.let { BufferedInputStream(it).use { input -> input.readBytes() } } ?: ByteArray(0)
            if (code !in 200..299) {
                val message = payload.toString(StandardCharsets.UTF_8).take(240)
                throw IllegalStateException("Emby HTTP $code${if (message.isBlank()) "" else ": $message"}")
            }
            return payload
        } finally {
            connection.disconnect()
        }
    }

    private fun authHeader(): String = "MediaBrowser Client=\"$CLIENT_NAME\", Device=\"Android TV\", DeviceId=\"$deviceId\", Version=\"$CLIENT_VERSION\""
    private fun enc(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.toString())
}
