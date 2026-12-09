package com.zaagforge.studio.music

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import com.zaagforge.studio.model.AudioTrackItem
import com.zaagforge.studio.model.CachedDeezerPreview
import com.zaagforge.studio.model.DeezerSearchTrack
import com.zaagforge.studio.model.ParsedStreamingLink
import com.zaagforge.studio.model.ResolvedStreamingTrack
import com.zaagforge.studio.model.StreamingProvider
import com.zaagforge.studio.model.TrackSourceType
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer

/**
 * Unified local audio library + hybrid streaming bridge:
 * - Local MediaStore.Audio scanner (MP3, WAV, FLAC, M4A, OGG) with subfolder & size metadata
 * - 2 Built-in C++20 Demo Tracks (instant zero-setup remix testing)
 * - Deezer Public API search & official 30s MP3 preview cache manager (list / replay / delete / clear)
 * - Spotify / SoundCloud / Deezer share-link parser & public oEmbed resolver with automatic
 *   local MP3 matching + 1-tap Deezer 30s preview fallback.
 */
object LibraryAndStreamingRepository {

    private const val PREVIEW_CACHE_SUBDIR = "deezer_previews"

    val builtInDemos: List<AudioTrackItem> = listOf(
        AudioTrackItem(
            id = "demo_synthpop_128",
            title = "Neon Skyline (Demo Vocal-Synth 128 BPM)",
            artist = "ZAAGFORGE Built-In",
            durationMs = 32_000L,
            sourceType = TrackSourceType.BUILTIN_DEMO,
            demoStyleIndex = 0
        ),
        AudioTrackItem(
            id = "demo_trap_140",
            title = "Midnight Voltage (Demo Dark Trap 140 BPM)",
            artist = "ZAAGFORGE Built-In",
            durationMs = 32_000L,
            sourceType = TrackSourceType.BUILTIN_DEMO,
            demoStyleIndex = 1
        )
    )

    fun scanLocalAudioTracks(context: Context): List<AudioTrackItem> {
        val result = ArrayList<AudioTrackItem>()
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.RELATIVE_PATH
        )
        val selection = "${MediaStore.Audio.Media.SIZE} > 4096 AND ${MediaStore.Audio.Media.IS_PENDING} = 0 " +
            "AND (${MediaStore.Audio.Media.DURATION} >= 3000 OR ${MediaStore.Audio.Media.DURATION} IS NULL OR ${MediaStore.Audio.Media.DURATION} = 0)"
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        runCatching {
            context.contentResolver.query(collection, projection, selection, null, sortOrder)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val nameCol = c.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val sizeCol = c.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val relCol = c.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)

                while (c.moveToNext() && result.size < 250) {
                    val rel = if (relCol >= 0) c.getString(relCol).orEmpty() else ""
                    if (rel.contains("ZaagForge", ignoreCase = true)) continue
                    val id = c.getLong(idCol)
                    val displayName = if (nameCol >= 0) c.getString(nameCol).orEmpty() else ""
                    val rawTitle = c.getString(titleCol).orEmpty()
                    val title = rawTitle.takeIf { it.isNotBlank() && it != "<unknown>" }
                        ?: displayName.substringBeforeLast('.').takeIf { it.isNotBlank() }
                        ?: "Audio #$id"
                    val rawArtist = c.getString(artistCol).orEmpty()
                    val artist = if (rawArtist.isBlank() || rawArtist == "<unknown>") "Artiste local" else rawArtist
                    val dur = c.getLong(durCol).coerceAtLeast(0L)
                    val size = if (sizeCol >= 0) c.getLong(sizeCol).coerceAtLeast(0L) else 0L
                    val uri = ContentUris.withAppendedId(collection, id)
                    result.add(
                        AudioTrackItem(
                            id = "local_$id",
                            title = title,
                            artist = artist,
                            durationMs = dur,
                            sourceType = TrackSourceType.LOCAL_MEDIASTORE,
                            uriString = uri.toString(),
                            sizeBytes = size,
                            relativePath = rel
                        )
                    )
                }
            }
        }
        return result
    }

    fun searchDeezer(query: String, limit: Int = 15): List<DeezerSearchTrack> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val jsonStr = httpGetOrThrow("https://api.deezer.com/search?q=$encoded&limit=$limit")
        val root = JSONObject(jsonStr)
        val data = root.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<DeezerSearchTrack>(data.length())
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val preview = item.optString("preview", "")
            if (preview.isBlank()) continue
            val artistObj = item.optJSONObject("artist")
            val albumObj = item.optJSONObject("album")
            out.add(
                DeezerSearchTrack(
                    id = item.optLong("id", i.toLong()),
                    title = item.optString("title", "Titre inconnu"),
                    artist = artistObj?.optString("name", "Artiste inconnu") ?: "Artiste inconnu",
                    album = albumObj?.optString("title", "") ?: "",
                    durationSec = item.optInt("duration", 30),
                    previewUrl = preview,
                    coverUrl = albumObj?.optString("cover_medium", "") ?: ""
                )
            )
        }
        return out
    }

    fun downloadPreviewToCache(
        context: Context,
        previewUrl: String,
        trackId: Long,
        title: String = "",
        artist: String = ""
    ): File {
        val cacheDir = File(context.cacheDir, PREVIEW_CACHE_SUBDIR).apply { mkdirs() }
        val target = File(cacheDir, "dz_$trackId.mp3")
        val temp = File(cacheDir, "dz_${trackId}_${System.currentTimeMillis()}.tmp")
        val conn = (URL(previewUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ZaagForge/4.1")
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("Téléchargement aperçu Deezer échoué (HTTP ${conn.responseCode}).")
            }
            conn.inputStream.use { inp ->
                FileOutputStream(temp).use { out -> inp.copyTo(out) }
            }
            if (temp.length() <= 1024L) {
                throw IllegalStateException("Aperçu Deezer vide ou incomplet.")
            }
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            if (title.isNotBlank() || artist.isNotBlank()) {
                val metaFile = File(cacheDir, "dz_$trackId.json")
                runCatching {
                    val obj = JSONObject()
                    obj.put("id", trackId.toString())
                    obj.put("title", title.trim().ifBlank { "Aperçu Deezer #$trackId" })
                    obj.put("artist", artist.trim().ifBlank { "Deezer" })
                    metaFile.writeText(obj.toString())
                }
            }
        } catch (t: Throwable) {
            runCatching { temp.delete() }
            throw t
        } finally {
            conn.disconnect()
        }
        return target
    }

    fun listCachedDeezerPreviews(context: Context): List<CachedDeezerPreview> {
        val cacheDir = File(context.cacheDir, PREVIEW_CACHE_SUBDIR)
        if (!cacheDir.exists() || !cacheDir.isDirectory) return emptyList()
        return cacheDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".mp3", ignoreCase = true) && it.length() > 1024L }
            ?.sortedByDescending { it.lastModified() }
            ?.map { mp3 ->
                val baseId = mp3.nameWithoutExtension
                val metaFile = File(cacheDir, "$baseId.json")
                val (title, artist) = parseCachedPreviewMeta(
                    jsonRaw = runCatching { if (metaFile.exists()) metaFile.readText() else null }.getOrNull(),
                    fallbackBaseName = baseId
                )
                CachedDeezerPreview(
                    id = baseId,
                    title = title,
                    artist = artist,
                    filePath = mp3.absolutePath,
                    sizeBytes = mp3.length(),
                    lastModifiedMs = mp3.lastModified()
                )
            }
            ?: emptyList()
    }

    fun deleteCachedDeezerPreview(filePath: String): Boolean {
        val mp3 = File(filePath)
        val meta = File(mp3.parentFile, "${mp3.nameWithoutExtension}.json")
        runCatching { if (meta.exists()) meta.delete() }
        return !mp3.exists() || mp3.delete()
    }

    fun clearAllCachedDeezerPreviews(context: Context): Int {
        val cacheDir = File(context.cacheDir, PREVIEW_CACHE_SUBDIR)
        if (!cacheDir.exists() || !cacheDir.isDirectory) return 0
        var deletedMp3s = 0
        cacheDir.listFiles()?.forEach { f ->
            if (f.isFile) {
                val isMp3 = f.name.endsWith(".mp3", ignoreCase = true)
                if (f.delete() && isMp3) deletedMp3s++
            }
        }
        return deletedMp3s
    }

    internal fun parseCachedPreviewMeta(jsonRaw: String?, fallbackBaseName: String): Pair<String, String> {
        if (!jsonRaw.isNullOrBlank()) {
            val parsed = runCatching {
                val obj = JSONObject(jsonRaw)
                val t = obj.optString("title", "").trim()
                val a = obj.optString("artist", "").trim()
                if (t.isNotBlank()) t to a.ifBlank { "Deezer" } else null
            }.getOrNull()
            if (parsed != null) return parsed
        }
        val cleanId = fallbackBaseName.removePrefix("dz_")
        return "Aperçu Deezer #$cleanId" to "Deezer (cache 30 s)"
    }

    /** Pure-Kotlin testable URL extractor & provider classifier for Spotify / SoundCloud / Deezer links. */
    fun parseStreamingLink(rawText: String): ParsedStreamingLink? {
        val urlMatch = Regex("https?://\\S+").find(rawText.trim())?.value ?: return null
        val cleanUrl = urlMatch.trimEnd('.', ',', ';', ')', ']', '"', '\'')
        val lower = cleanUrl.lowercase()

        return when {
            lower.contains("open.spotify.com") || lower.contains("spotify.link") || lower.contains("spotify.com") -> {
                val trackId = Regex("/track/([A-Za-z0-9]+)").find(cleanUrl)?.groupValues?.getOrNull(1)
                ParsedStreamingLink(StreamingProvider.SPOTIFY, cleanUrl, trackId)
            }
            lower.contains("soundcloud.com") || lower.contains("on.soundcloud.com") -> {
                ParsedStreamingLink(StreamingProvider.SOUNDCLOUD, cleanUrl, null)
            }
            lower.contains("deezer.com") || lower.contains("deezer.page.link") -> {
                val trackId = Regex("/track/([0-9]+)").find(cleanUrl)?.groupValues?.getOrNull(1)
                ParsedStreamingLink(StreamingProvider.DEEZER, cleanUrl, trackId)
            }
            else -> ParsedStreamingLink(StreamingProvider.UNKNOWN, cleanUrl, null)
        }
    }

    /** Pure-Kotlin normalized fuzzy matcher to pair a shared Spotify/SoundCloud/Deezer track with a local MP3. */
    fun findBestLocalMatch(
        title: String,
        artist: String,
        localTracks: List<AudioTrackItem>
    ): AudioTrackItem? {
        val targetTokens = tokenize("$title $artist")
        val titleTokens = tokenize(title)
        if (titleTokens.isEmpty() || localTracks.isEmpty()) return null

        var bestItem: AudioTrackItem? = null
        var bestScore = 0f
        for (item in localTracks) {
            val candTokens = tokenize("${item.title} ${item.artist}")
            if (candTokens.isEmpty()) continue
            val titleHits = titleTokens.count { it in candTokens }.toFloat() / titleTokens.size
            val allHits = targetTokens.count { it in candTokens }.toFloat() / targetTokens.size.coerceAtLeast(1)
            val score = titleHits * 0.70f + allHits * 0.30f
            if (score > bestScore) {
                bestScore = score
                bestItem = item
            }
        }
        return if (bestScore >= 0.58f) bestItem else null
    }

    fun resolveStreamingLink(
        rawText: String,
        localTracks: List<AudioTrackItem>
    ): ResolvedStreamingTrack? {
        val parsed = parseStreamingLink(rawText) ?: return null
        var title = ""
        var artist = ""
        var deezerDirect: DeezerSearchTrack? = null

        when (parsed.provider) {
            StreamingProvider.DEEZER -> {
                val id = parsed.trackId
                if (!id.isNullOrBlank()) {
                    val jsonStr = httpGet("https://api.deezer.com/track/$id")
                    if (jsonStr != null) {
                        val obj = JSONObject(jsonStr)
                        title = obj.optString("title", "")
                        artist = obj.optJSONObject("artist")?.optString("name", "") ?: ""
                        val preview = obj.optString("preview", "")
                        if (preview.isNotBlank()) {
                            deezerDirect = DeezerSearchTrack(
                                id = obj.optLong("id", id.toLongOrNull() ?: 0L),
                                title = title.ifBlank { "Deezer #$id" },
                                artist = artist.ifBlank { "Deezer" },
                                album = obj.optJSONObject("album")?.optString("title", "") ?: "",
                                durationSec = obj.optInt("duration", 30),
                                previewUrl = preview,
                                coverUrl = obj.optJSONObject("album")?.optString("cover_medium", "") ?: ""
                            )
                        }
                    }
                }
            }
            StreamingProvider.SPOTIFY -> {
                val enc = URLEncoder.encode(parsed.cleanUrl, "UTF-8")
                val jsonStr = httpGet("https://open.spotify.com/oembed?url=$enc")
                if (jsonStr != null) {
                    val obj = JSONObject(jsonStr)
                    val rawTitle = obj.optString("title", "")
                    val author = obj.optString("author_name", "")
                    title = rawTitle
                    artist = author
                }
            }
            StreamingProvider.SOUNDCLOUD -> {
                val enc = URLEncoder.encode(parsed.cleanUrl, "UTF-8")
                val jsonStr = httpGet("https://soundcloud.com/oembed?format=json&url=$enc")
                if (jsonStr != null) {
                    val obj = JSONObject(jsonStr)
                    val rawTitle = obj.optString("title", "")
                    val author = obj.optString("author_name", "")
                    // SoundCloud oEmbed often returns "Track by Artist"
                    val cleanedTitle = rawTitle.substringBefore(" by ").trim()
                    title = cleanedTitle.ifBlank { rawTitle }
                    artist = author
                }
            }
            StreamingProvider.UNKNOWN -> Unit
        }

        if (title.isBlank()) return null

        val localMatch = findBestLocalMatch(title, artist, localTracks)
        val deezerFallback = deezerDirect ?: runCatching {
            searchDeezer("$title $artist".trim(), limit = 3).firstOrNull()
        }.getOrNull()

        return ResolvedStreamingTrack(
            provider = parsed.provider,
            title = title,
            artist = artist.ifBlank { parsed.provider.name },
            sourceUrl = parsed.cleanUrl,
            matchedLocalTrack = localMatch,
            deezerFallback = deezerFallback
        )
    }

    internal fun tokenize(text: String): Set<String> {
        val norm = Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .lowercase()
            .replace(Regex("\\([^)]*\\)|\\[[^]]*]"), " ")
            .replace(Regex("[^a-z0-9 ]"), " ")
        return norm.split(Regex("\\s+"))
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .toSet()
    }

    private val STOP_WORDS = setOf("feat", "ft", "official", "video", "audio", "remix", "edit", "radio", "the", "and")

    private fun httpGetOrThrow(urlStr: String): String {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 10_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "ZaagForge/4.1")
            }
            val code = conn.responseCode
            if (code in 200..299) {
                return conn.inputStream.bufferedReader().use { it.readText() }
            }
            throw IOException("HTTP $code")
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpGet(urlStr: String): String? = runCatching { httpGetOrThrow(urlStr) }.getOrNull()
}
