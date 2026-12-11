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
        val runTimeTicks: Long?,
        val productionYear: Int? = null,
        val communityRating: Double? = null,
        val genres: List<String> = emptyList(),
        val seriesName: String? = null,
        val indexNumber: Int? = null,
        val parentIndexNumber: Int? = null,
        val playbackPositionTicks: Long? = null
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

    fun items(
        parentId: String? = null,
        itemTypes: String = "Movie,Series,Episode,Video",
        limit: Int = 60,
        sortBy: String = "DateCreated,SortName",
        searchTerm: String? = null,
        startIndex: Int = 0
    ): List<MediaItem> {
        val query = linkedMapOf(
            "IncludeItemTypes" to itemTypes,
            "Recursive" to "true",
            "Fields" to DETAIL_FIELDS,
            "Limit" to limit.coerceIn(1, 100).toString(),
            "StartIndex" to startIndex.coerceAtLeast(0).toString(),
            "SortBy" to sortBy,
            "SortOrder" to "Descending"
        )
        if (parentId != null) query["ParentId"] = parentId
        if (!searchTerm.isNullOrBlank()) query["SearchTerm"] = searchTerm
        val encoded = query.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        val root = JSONObject(request("/Users/$userId/Items?$encoded"))
        val array = root.optJSONArray("Items") ?: JSONArray()
        return buildList { for (i in 0 until array.length()) array.optJSONObject(i)?.let { add(parseItem(it)) } }
    }

    fun resumeItems(limit: Int = 20): List<MediaItem> {
        val query = "Limit=${limit.coerceIn(1, 50)}&Fields=${enc(DETAIL_FIELDS)}"
        val root = JSONObject(request("/Users/$userId/Items/Resume?$query"))
        val array = root.optJSONArray("Items") ?: JSONArray()
        return buildList { for (i in 0 until array.length()) array.optJSONObject(i)?.let { add(parseItem(it)) } }
    }

    fun itemDetails(itemId: String): MediaItem = parseItem(JSONObject(request("/Users/$userId/Items/${enc(itemId)}?Fields=${enc(DETAIL_FIELDS)}")))

    fun seasons(seriesId: String): List<MediaItem> {
        val root = JSONObject(request("/Shows/${enc(seriesId)}/Seasons?UserId=${enc(userId)}&Fields=${enc(DETAIL_FIELDS)}"))
        val array = root.optJSONArray("Items") ?: JSONArray()
        return buildList { for (i in 0 until array.length()) array.optJSONObject(i)?.let { add(parseItem(it)) } }
    }

    fun episodes(seriesId: String, seasonId: String): List<MediaItem> {
        val root = JSONObject(request("/Shows/${enc(seriesId)}/Episodes?SeasonId=${enc(seasonId)}&UserId=${enc(userId)}&Fields=${enc(DETAIL_FIELDS)}"))
        val array = root.optJSONArray("Items") ?: JSONArray()
        return buildList { for (i in 0 until array.length()) array.optJSONObject(i)?.let { add(parseItem(it)) } }
    }

    private fun parseItem(item: JSONObject): MediaItem {
        val imageTags = item.optJSONObject("ImageTags")
        val backdrop = item.optJSONArray("BackdropImageTags")
        val userData = item.optJSONObject("UserData")
        val genres = item.optJSONArray("Genres")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter(String::isNotBlank) }.orEmpty()
        return MediaItem(
            id = item.optString("Id"), name = item.optString("Name", "未命名"), type = item.optString("Type", "Video"),
            overview = item.optString("Overview", ""), imageTag = imageTags?.optString("Primary")?.takeIf { it.isNotBlank() },
            backdropTag = backdrop?.optString(0)?.takeIf { it.isNotBlank() }, runTimeTicks = item.takeIf { it.has("RunTimeTicks") }?.optLong("RunTimeTicks"),
            productionYear = item.optInt("ProductionYear").takeIf { it > 0 }, communityRating = item.optDouble("CommunityRating").takeIf { it > 0 },
            genres = genres, seriesName = item.optString("SeriesName").takeIf { it.isNotBlank() },
            indexNumber = item.optInt("IndexNumber").takeIf { it > 0 }, parentIndexNumber = item.optInt("ParentIndexNumber").takeIf { it > 0 },
            playbackPositionTicks = userData?.optLong("PlaybackPositionTicks")?.takeIf { it > 0 }
        )
    }

    companion object { private const val DETAIL_FIELDS = "Overview,ImageTags,BackdropImageTags,RunTimeTicks,MediaSources,ProductionYear,CommunityRating,Genres,SeriesName,IndexNumber,ParentIndexNumber,UserData" }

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

    fun imageUrl(itemId: String, tag: String?, width: Int = 360, type: String = "Primary"): String? {
        if (tag.isNullOrBlank()) return null
        val safeType = type.takeIf { it.matches(Regex("[A-Za-z]+")) } ?: "Primary"
        return "$server/Items/${enc(itemId)}/Images/$safeType?maxWidth=${width.coerceIn(64, 1920)}&tag=${enc(tag)}&api_key=${enc(accessToken)}"
    }

    fun imageBytes(url: String): ByteArray = requestBytes(url, maxBytes = 4 * 1024 * 1024)

    private fun request(path: String, method: String = "GET", body: String? = null): String {
        return requestBytes("$server$path", method, body).toString(StandardCharsets.UTF_8)
    }

    private fun requestBytes(url: String, method: String = "GET", body: String? = null, maxBytes: Int = 8 * 1024 * 1024): ByteArray {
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
            val payload = stream?.let { BufferedInputStream(it).use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= maxBytes) { "Emby response too large" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } } ?: ByteArray(0)
            if (code !in 200..299) {
                throw IllegalStateException("Emby HTTP $code")
            }
            return payload
        } finally {
            connection.disconnect()
        }
    }

    private fun authHeader(): String = "MediaBrowser Client=\"$CLIENT_NAME\", Device=\"Android TV\", DeviceId=\"$deviceId\", Version=\"$CLIENT_VERSION\""
    private fun enc(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.toString())
}
