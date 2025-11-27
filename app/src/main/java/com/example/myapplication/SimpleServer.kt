package com.example.myapplication

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.regex.Pattern
import java.text.Normalizer


// 🕒 Timestamped BPM sync storage
private var bpmSyncState: String = """{"bpm":120,"serverTime":0,"startLineIndex":0}"""


class SimpleServer(
    private val context: Context,
    port: Int = 53398
) : NanoHTTPD(port) {

    data class SharedState(
        var lyrics: String = "",
        var bpm: Int = 120,
        var beatsPerScroll: Int = 8,
        var pxPerScroll: Int = 40,
        var lineIndex: Double = 0.0,
        var indicatorIndex: Int = 0,
        var lyricsDirty: Boolean = true // include lyrics on next GET
    ) {
        fun updateFromJson(json: String) {
            val obj = JSONObject(json)
            val lAny = obj.opt("lyrics")
            if (lAny != null) {
                lyrics = when (lAny) {
                    is JSONArray -> (0 until lAny.length()).joinToString("\n") { decodeUnicode(lAny.getString(it)) }
                    is String -> decodeUnicode(lAny)
                    else -> ""
                }
                lyricsDirty = true
            }

            bpm = obj.optDouble("bpm", bpm.toDouble()).toInt()
            beatsPerScroll = obj.optDouble("beatsPerScroll", beatsPerScroll.toDouble()).toInt()
            pxPerScroll = obj.optDouble("pxPerScroll", pxPerScroll.toDouble()).toInt()
            lineIndex = obj.optDouble("lineIndex", lineIndex.toDouble())
            indicatorIndex = obj.optDouble("indicatorIndex", indicatorIndex.toDouble()).toInt()
        }

        fun toJson(includeLyrics: Boolean = true): String {
            return JSONObject().apply {
                if (includeLyrics) put("lyrics", lyrics)
                put("bpm", bpm)
                put("beatsPerScroll", beatsPerScroll)
                put("pxPerScroll", pxPerScroll)
                put("lineIndex", lineIndex)
                put("indicatorIndex", indicatorIndex)
            }.toString()
        }

        @Suppress("unused")
        private fun decodeUnicode(input: String): String {
            val pattern = Pattern.compile("\\\\u([0-9a-fA-F]{4})")
            val matcher = pattern.matcher(input)
            val sb = StringBuffer()
            while (matcher.find()) {
                val codePoint = Integer.parseInt(matcher.group(1), 16)
                matcher.appendReplacement(sb, String(Character.toChars(codePoint)))
            }
            matcher.appendTail(sb)
            return sb.toString()
        }
    }

    private val sharedState = SharedState()
    private val syncFile = File(context.filesDir, "sync_state.json")

    init {
        if (!syncFile.exists()) {
            sharedState.lineIndex = 0.0
            sharedState.indicatorIndex = 0
            sharedState.lyricsDirty = true
            syncFile.writeText(sharedState.toJson(includeLyrics = true), Charsets.UTF_8)
            Log.i("SERVER", "Initialized shared state: lineIndex = 0, indicatorIndex = 0")
        } else {
            Log.i("SERVER", "Loaded existing sync state")
            // try to load existing state (best-effort)
            kotlin.runCatching {
                val data = JSONObject(syncFile.readText(Charsets.UTF_8))   // 👈 enforce UTF-8 here
                sharedState.lyrics = data.optString("lyrics", "")
                sharedState.bpm = data.optInt("bpm", 120)
                sharedState.beatsPerScroll = data.optInt("beatsPerScroll", 8)
                sharedState.pxPerScroll = data.optInt("pxPerScroll", 40)
                sharedState.lineIndex = data.optDouble("lineIndex", 0.0)
                sharedState.indicatorIndex = data.optInt("indicatorIndex", 0)
                sharedState.lyricsDirty = true
            }
        }
    }

    fun resetSharedState(): String {
        sharedState.lineIndex = 0.0
        sharedState.indicatorIndex = 0
        sharedState.lyricsDirty = true
        syncFile.writeText(sharedState.toJson(includeLyrics = true), Charsets.UTF_8) // 👈 enforce UTF-8
        Log.i("SERVER", "Manually reset shared state: lineIndex = 0, indicatorIndex = 0")
        return "Shared state reset."
    }

    private fun normalizeText(s: String): String {
        val cleaned = s
            .replace(Regex("[\u2018\u2019]"), "'")     // curly single quotes → '
            .replace(Regex("[\u201C\u201D]"), "\"")    // curly double quotes → "
            .replace(Regex("[\u2013\u2014]"), "-")     // en/em dashes → -
            .replace(Regex("\u2026"), "...")           // ellipsis → ...
            .replace(Regex("\r\n?"), "\n")             // normalize newlines
        return Normalizer.normalize(cleaned, Normalizer.Form.NFC)
    }

    override fun serve(session: IHTTPSession): Response {
        return when (session.uri) {
            "/" -> {
                val html = context.assets.open("index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
                newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }

            "/api/hello" -> {
                val json = """{"message": "Hello from Android"}"""
                newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", json)
            }

            "/upload" -> {
                if (session.method == Method.POST) {
                    val tmpDir = context.cacheDir
                    val fileName = "upload_${System.currentTimeMillis()}.txt"
                    val outFile = File(tmpDir, fileName)

                    try {
                        // ✅ Write the raw socket stream directly — avoid parseBody (Latin-1 bug)
                        val inputStream = session.inputStream
                        outFile.outputStream().use { output -> inputStream.copyTo(output) }
                        Log.i("SERVER", "📥 Wrote raw upload to ${outFile.absolutePath} (${outFile.length()} bytes)")

                        // ✅ Decode properly
                        val rawBytes = outFile.readBytes()
                        var text = String(rawBytes, Charsets.UTF_8)

                        // ✅ Detect broken UTF-8 → retry as Windows-1252
                        if (text.contains("�") || text.contains("Ã") || text.contains("Â")) {
                            Log.w("SERVER", "⚠️ UTF-8 looked broken, retrying Windows-1252 decode")
                            text = String(rawBytes, Charsets.ISO_8859_1)
                        }

                        // ✅ Normalize punctuation and accents
                        val cleanedText = normalizeText(text)
                        sharedState.lyrics = cleanedText
                        sharedState.lyricsDirty = true
                        syncFile.writeText(sharedState.toJson(includeLyrics = true), Charsets.UTF_8)

                        Log.i("SERVER", "✅ Saved cleaned UTF-8 lyrics (${cleanedText.length} chars)")
                    } catch (e: Exception) {
                        Log.e("SERVER", "❌ Upload read error: ${e.message}", e)
                        return newFixedLengthResponse(
                            Response.Status.INTERNAL_ERROR,
                            "text/plain; charset=utf-8",
                            "Upload failed: ${e.message}"
                        )
                    }

                    newFixedLengthResponse(
                        Response.Status.OK,
                        "text/plain; charset=utf-8",
                        "✅ Lyrics uploaded and saved."
                    )
                } else {
                    newFixedLengthResponse("Use POST to upload")
                }
            }

            "/data/settings.json" -> {
                val file = File(context.filesDir, "settings.json")
                if (!file.exists()) file.writeText("{}")

                return when (session.method) {
                    Method.GET -> newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", file.readText())
                    Method.POST -> {
                        val body = HashMap<String, String>()
                        session.parseBody(body)
                        val payload = body["postData"] ?: "{}"
                        file.writeText(payload)
                        newFixedLengthResponse("Saved")
                    }
                    else -> newFixedLengthResponse("Method not allowed")
                }
            }

            "/ping" -> {
                return newFixedLengthResponse("pong")
            }

            "/sync_bpm" -> {
                val file = File(context.filesDir, "bpm_sync.json")
                if (!file.exists()) {
                    file.writeText(
                        """{"bpm":120,"serverTime":0,"startLineIndex":0,"scrollState":0,"indicatorTop":0}"""
                    )
                }

                return when (session.method) {
                    Method.GET -> {
                        Log.d("SYNC_BPM", "🟢 [GET] bpm_sync.json requested by ${session.remoteIpAddress}")
                        val content = file.readText()
                        Log.d("SYNC_BPM", "📤 [GET] Returning content: $content")
                        newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", content)
                    }

                    Method.POST -> {
                        val body = HashMap<String, String>()
                        session.parseBody(body)
                        val payload = body["postData"] ?: "{}"
                        file.writeText(payload)

                        Log.d("SYNC_BPM", "📥 [POST] Received BPM sync payload: $payload")
                        newFixedLengthResponse("BPM sync saved")
                    }

                    else -> newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, "text/plain", "Method not allowed")
                }
            }

            "/sync" -> {
                return when (session.method) {
                    Method.GET -> {
                        val params = session.parameters
                        val forceInit = params["init"]?.firstOrNull() == "1"
                        val includeLyrics = forceInit || sharedState.lyricsDirty
                        val data = sharedState.toJson(includeLyrics)

                        Log.d("SYNC", "🟢 [GET] Served to client ${session.remoteIpAddress}")
                        Log.d("SYNC", "🧾 includeLyrics=$includeLyrics, lineIndex=${sharedState.lineIndex}, indicatorIndex=${sharedState.indicatorIndex}")

                        // Reset lyricsDirty flag
                        if (includeLyrics) {
                            sharedState.lyricsDirty = false
                            syncFile.writeText(sharedState.toJson(includeLyrics = true), Charsets.UTF_8)
                            Log.d("SYNC", "💾 Marked lyrics clean and persisted to sync_state.json")
                        }

                        // 🆕 Merge bpm_sync.json into response
                        val bpmFile = File(context.filesDir, "bpm_sync.json")
                        val mergedJson = JSONObject(data)

                        if (bpmFile.exists()) {
                            val bpmText = bpmFile.readText()
                            Log.d("SYNC", "📖 [GET] Reading bpm_sync.json: $bpmText")
                            val bpmJson = JSONObject(bpmText)

                            mergedJson.put("bpm", bpmJson.optDouble("bpm", 120.0))
                            mergedJson.put("serverTime", bpmJson.optLong("serverTime", 0L))
                            mergedJson.put("startLineIndex", bpmJson.optDouble("startLineIndex", 0.0))  // ✅ keep decimals
                            mergedJson.put("scrollState", bpmJson.optInt("scrollState", 0))
                            mergedJson.put("indicatorTop", bpmJson.optDouble("indicatorTop", 0.0))

                            // ✅ ensure fractional precision for the main line index
                            mergedJson.put("lineIndex", sharedState.lineIndex)

                            Log.d(
                                "SYNC",
                                "✅ [GET] Merged bpm_sync → scrollState=${bpmJson.optInt("scrollState", 0)}, indicatorTop=${bpmJson.optDouble("indicatorTop", 0.0)}"
                            )
                        } else {
                            Log.w("SYNC", "⚠️ bpm_sync.json missing — using defaults")
                        }

                        val finalJson = mergedJson.toString()
                        Log.d("SYNC", "🪶 Final merged JSON → $finalJson")
                        Log.d("SYNC", "📤 [GET] lineIndex=${sharedState.lineIndex} served to viewer ${session.remoteIpAddress}")

                        newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", finalJson)
                    }

                    Method.POST -> {
                        val contentLength = session.headers["content-length"]?.toIntOrNull() ?: 0
                        val rawBytes = ByteArray(contentLength)
                        session.inputStream.read(rawBytes)
                        val body = String(rawBytes, Charsets.UTF_8)

                        Log.d("SYNC", "🟡 [POST] Received raw ${rawBytes.size} bytes from controller ${session.remoteIpAddress}")
                        Log.d("SYNC", "🪶 BODY PREVIEW START >>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>")
                        Log.d("SYNC", body.take(400))
                        Log.d("SYNC", "🪶 BODY PREVIEW END   <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<")

                        if (body.trim().startsWith("{")) {
                            sharedState.updateFromJson(body)
                            sharedState.lyrics = normalizeText(sharedState.lyrics)

                            // ✅ Force next GET to include full new lyrics
                            sharedState.lyricsDirty = true
                            Log.d("SYNC", "🧹 [POST] lyricsDirty set → true (new lyrics will be sent to all viewers)")
                            Log.d("SYNC", "📥 [POST] lineIndex=${sharedState.lineIndex} updated by controller ${session.remoteIpAddress}")


                            syncFile.writeText(sharedState.toJson(includeLyrics = true), Charsets.UTF_8)
                            Log.d("SYNC", "✅ Controller updated and saved UTF-8 lyrics cleanly.")

                            // 🆕 Persist scrollState + indicatorTop to bpm_sync.json
                            try {
                                val json = JSONObject(body)
                                val st = json.optInt("scrollState", -1)
                                val top = json.optDouble("indicatorTop", -1.0)
                                Log.d("SYNC", "📦 [DEBUG] Received scrollState=$st, indicatorTop=$top from controller")

                                val bpmObj = JSONObject().apply {
                                    put("bpm", json.optDouble("bpm", 120.0))
                                    put("serverTime", System.currentTimeMillis())
                                    put("startLineIndex", json.optDouble("lineIndex", 0.0))  // ✅ keep fractional value
                                    put("scrollState", st)
                                    put("indicatorTop", top)
                                }

                                val bpmFile = File(context.filesDir, "bpm_sync.json")
                                bpmFile.writeText(bpmObj.toString())

                                Log.d("SYNC", "💾 Updated bpm_sync.json → ${bpmObj.toString()}")
                            } catch (e: Exception) {
                                Log.e("SYNC", "❌ Failed to update bpm_sync.json", e)
                            }
                        } else {
                            Log.w("SYNC", "⚠️ Invalid JSON body: $body")
                        }

                        newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", "OK")
                    }

                    else -> newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, "text/plain; charset=utf-8", "Method Not Allowed")
                }
            }


            "/control" -> {
                if (session.method == Method.POST) {
                    val map = HashMap<String, String>()
                    session.parseBody(map)
                    val postData = map["postData"] ?: "{}"
                    sharedState.updateFromJson(postData)
                    syncFile.writeText(sharedState.toJson(includeLyrics = true), Charsets.UTF_8)
                    newFixedLengthResponse("OK")
                } else {
                    newFixedLengthResponse("Only POST allowed")
                }
            }

            "/reset" -> {
                val result = resetSharedState()
                newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", result)
            }

            else -> {
                if (session.uri.startsWith("/static/")) {
                    val assetPath = session.uri.removePrefix("/")
                    return try {
                        val mime = getMimeType(assetPath) + "; charset=utf-8"
                        val result = runCatching {
                            val data = context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
                            newFixedLengthResponse(Response.Status.OK, mime, data)
                        }.getOrElse { e ->
                            Log.e("STATIC", "Error loading $assetPath: ${e.message}")
                            newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Static file not found")
                        }
                        result
                    } catch (e: Exception) {
                        newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Static file not found")
                    }
                }

                newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "404 Not Found")
            }
        }
    }

    private fun getMimeType(path: String): String {
        return when {
            path.endsWith(".js") -> "application/javascript"
            path.endsWith(".css") -> "text/css"
            path.endsWith(".json") -> "application/json"
            path.endsWith(".html") -> "text/html"
            path.endsWith(".png") -> "image/png"
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            else -> "text/plain"
        }
    }

    @Suppress("unused")
    private fun getLocalIpAddress(): String {
        val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ipInt = wifiManager.connectionInfo.ipAddress
        return java.net.InetAddress.getByAddress(
            byteArrayOf(
                (ipInt and 0xff).toByte(),
                (ipInt shr 8 and 0xff).toByte(),
                (ipInt shr 16 and 0xff).toByte(),
                (ipInt shr 24 and 0xff).toByte()
            )
        ).hostAddress ?: "Unknown IP"
    }
}
