// SPDX-License-Identifier: GPL-3.0-only
package com.hgtv.star.core

import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPOutputStream

/**
 * Android v5 playback source (ported from N3urda/hongguoTV 0.16.36).
 *
 * Primary: POST https://reading.snssdk.com/novel/player/video_model/v1/ (gzip flat JSON, v5 signing).
 * Fallback: GET https://<host>/reading/bookapi/video_tab/multi_video_model/v1/ (v5 empty-body signing).
 * Supports both inline video_list (JSONObject / JSONArray) and fallback_api (codec_type=1,3).
 */
internal object MobilePlayback {
    private const val PRIMARY_HOST = "reading.snssdk.com"
    private val TAB_HOSTS = listOf(
        "api5-normal-sinfonlineb.fqnovel.com",
        "api5-normal-sinfonlinea.fqnovel.com",
        "api5-normal-hl.fqnovel.com",
        "api5-normal-lf.fqnovel.com",
    )
    private const val TAB_UA =
        "com.phoenix.read/73932 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)"

    private val v5Signer = Signer(mobileV5 = true)
    private val sessionCdid = UUID.randomUUID().toString()

    private data class Candidate(
        val url: String,
        val key: ByteArray?,
        val quality: Int,
        val isHevc: Boolean,
    )

    private fun query(device: Map<String, String>): Map<String, String> {
        val iid = device["iid"]?.takeIf { it.isNotBlank() } ?: VendorConstants.device.getValue("iid")
        val deviceId = device["device_id"]?.takeIf { it.isNotBlank() } ?: VendorConstants.device.getValue("device_id")
        val cdid = device["cdid"]?.takeIf { it.isNotBlank() } ?: sessionCdid
        return linkedMapOf(
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to "74732",
            "version_name" to "7.4.7.32",
            "update_version_code" to "74732",
            "manifest_version_code" to "74732",
            "os" to "android",
            "ssmix" to "a",
            "channel" to "update_64",
            "device_platform" to "android",
            "device_type" to "25053RT47C",
            "device_brand" to "Redmi",
            "os_version" to "16",
            "os_api" to "36",
            "ac" to "wifi",
            "language" to "zh",
            "host_abi" to "arm64-v8a",
            "iid" to iid,
            "cdid" to cdid,
            "device_id" to deviceId,
        )
    }

    fun fetchStream(
        id: String,
        maxQuality: Int,
        device: Map<String, String>,
        http: OkHttpClient,
        now: Long,
        onDeviceRejected: () -> Unit,
        onInvalidateModelCache: () -> Unit,
    ): StreamInfo {
        val transport = http.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()
        var lastError: IOException? = null

        // 1. Primary: POST https://reading.snssdk.com/novel/player/video_model/v1/
        try {
            val model = postVideoModel(id, device, transport, now, onDeviceRejected, onInvalidateModelCache)
            return resolveStream(model, maxQuality, transport)
        } catch (e: IOException) {
            if (isCancellation(e) || e is DeviceNotRegisteredException) throw e
            lastError = e
        }

        // 2. Fallback: GET /reading/bookapi/video_tab/multi_video_model/v1/ across hosts
        for (host in TAB_HOSTS) {
            try {
                val model = getVideoTabModel(id, device, transport, host, now, onDeviceRejected, onInvalidateModelCache)
                return resolveStream(model, maxQuality, transport)
            } catch (e: IOException) {
                if (isCancellation(e) || e is DeviceNotRegisteredException) throw e
                lastError = e
            }
        }

        throw lastError ?: IOException("播放接口暂不可用")
    }

    private fun isCancellation(e: IOException): Boolean =
        e.message == "请求已取消" || e is java.io.InterruptedIOException

    private fun postVideoModel(
        id: String,
        device: Map<String, String>,
        transport: OkHttpClient,
        now: Long,
        onDeviceRejected: () -> Unit,
        onInvalidateModelCache: () -> Unit,
    ): JSONObject {
        val values = query(device)
        val payload = JSONObject()
            .put("video_id", id)
            .put("video_id_type", 0)
            .put("device_level", 4)
            .put("need_all_video_definition", true)
            .put("need_mp4_align", false)
            .put("use_os_player", false)
            .put("video_platform", 1024)
            .put("source", 4)
            .put("from_video_id", "")

        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val bytes = output.toByteArray()

        val signed = v5Signer.signPlayback("https://$PRIMARY_HOST/novel/player/video_model/v1/", values, bytes, now)
        val request = Request.Builder()
            .url(signed.url)
            .header("User-Agent", System.getProperty("http.agent", "okhttp/4.12.0") ?: "okhttp/4.12.0")
            .header("Accept", "application/json")
            .header("Content-Encoding", "gzip")
            .header("x-ss-stub", MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02X".format(it) })
            .apply { signed.headers.forEach { (k, v) -> header(k, v) } }
            .post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        return executeModelRequest(request, id, transport, "v5-post", onDeviceRejected, onInvalidateModelCache)
    }

    private fun getVideoTabModel(
        id: String,
        device: Map<String, String>,
        transport: OkHttpClient,
        host: String,
        now: Long,
        onDeviceRejected: () -> Unit,
        onInvalidateModelCache: () -> Unit,
    ): JSONObject {
        val values = LinkedHashMap(query(device)).apply {
            put("video_id", id)
            put("video_id_type", "0")
            put("device_level", "1")
            put("need_all_video_definition", "1")
            put("need_mp4_align", "0")
            put("use_os_player", "0")
            put("video_platform", "1024")
            put("source", "0")
            put("from_video_id", "")
        }
        val signed = v5Signer.signPlayback("https://$host/reading/bookapi/video_tab/multi_video_model/v1/", values, ByteArray(0), now)
        val request = Request.Builder()
            .url(signed.url)
            .get()
            .header("User-Agent", TAB_UA)
            .header("Accept", "application/json; charset=utf-8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .apply {
                signed.headers.forEach { (k, v) -> header(k, v) }
                removeHeader("x-ss-stub")
                removeHeader("Content-Type")
                removeHeader("Content-Encoding")
            }
            .build()

        return executeModelRequest(request, id, transport, "v5-tab:$host", onDeviceRejected, onInvalidateModelCache)
    }

    private fun executeModelRequest(
        request: Request,
        id: String,
        transport: OkHttpClient,
        stage: String,
        onDeviceRejected: () -> Unit,
        onInvalidateModelCache: () -> Unit,
    ): JSONObject {
        return RequestScope.execute(transport.newCall(request)) { response ->
            if (!response.isSuccessful) {
                throw IOException("播放接口暂不可用（HTTP ${response.code}）")
            }
            val text = response.body?.string().orEmpty()
            if (text.isBlank()) {
                NetLog.emit("model stage=$stage bytes=0")
                throw IOException("播放接口暂不可用（空响应）")
            }
            val root = runCatching { JSONObject(text) }.getOrNull()
                ?: throw IOException("播放接口响应格式异常")
            val code = root.optInt("Code", root.optInt("code", 0))
            NetLog.emit("model stage=$stage bytes=${text.length} code=$code")
            if (code == 101000) {
                onDeviceRejected()
                onInvalidateModelCache()
                throw DeviceNotRegisteredException("播放接口暂不可用（101000）")
            }
            if (code != 0) {
                throw IOException("播放接口暂不可用（$code）")
            }
            extractModel(root, id) ?: throw IOException("播放接口暂不可用（没有播放模型）")
        }
    }

    private fun objectValue(value: Any?): JSONObject? = when (value) {
        is JSONObject -> value
        is String -> runCatching { JSONObject(value) }.getOrNull()
        else -> null
    }

    private fun extractModel(root: JSONObject, id: String): JSONObject? {
        val data = root.optJSONObject("data") ?: return null
        objectValue(data.opt("video_model"))?.let { return it }
        val tabData = data.optJSONObject("video_model_data")
        if (tabData != null) {
            objectValue(tabData.optJSONObject(id)?.opt("video_model"))?.let { return it }
        }
        val entries = data.optJSONObject("1004") ?: data
        objectValue(entries.optJSONObject(id)?.opt("video_model"))?.let { return it }
        val first = data.keys().asSequence().mapNotNull { data.optJSONObject(it) }.firstOrNull()
        return objectValue(first?.opt("video_model"))
    }

    private fun resolveStream(model: JSONObject, maxQuality: Int, transport: OkHttpClient): StreamInfo {
        val candidates = parseCandidates(model).toMutableList()
        var bestHevcQuality = candidates.filter { it.isHevc }.maxOfOrNull { it.quality } ?: 0
        if (bestHevcQuality < maxQuality) {
            val fallback = extractFallback(model)
            if (fallback != null) {
                val stripped = withoutVcubeTags(fallback)
                val probeUrls = buildList {
                    add(fallback.toHttpUrl().newBuilder().setQueryParameter("codec_type", "1").build().toString())
                    add(fallback.toHttpUrl().newBuilder().setQueryParameter("codec_type", "3").build().toString())
                    if (stripped != fallback) {
                        add(stripped)
                        add(stripped.toHttpUrl().newBuilder().setQueryParameter("codec_type", "1").build().toString())
                        add(stripped.toHttpUrl().newBuilder().setQueryParameter("codec_type", "3").build().toString())
                    }
                }.distinct()
                for (probeUrl in probeUrls) {
                    val extra = fetchFallbackCandidates(probeUrl, transport)
                    candidates += extra.filter { row -> candidates.none { it.url == row.url } }
                    bestHevcQuality = candidates.filter { it.isHevc }.maxOfOrNull { it.quality } ?: 0
                    if (bestHevcQuality >= maxQuality) break
                }
            }
        }
        if (candidates.isEmpty()) {
            throw IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        }
        val pool = candidates.filter { it.isHevc }.ifEmpty { candidates }
        val known = pool.filter { it.quality > 0 }.sortedByDescending { it.quality }
        val selected = known.firstOrNull { it.quality <= maxQuality }
            ?: known.lastOrNull()
            ?: pool.first()
        val quality = selected.quality
        val label = if (quality > 0) "${quality}P" + (if (quality > maxQuality) "（兼容资源）" else "") else "自动"
        val available = (known.ifEmpty { pool }).map { it.quality }.filter { it > 0 }.distinct()
        return StreamInfo(
            url = selected.url,
            key = selected.key,
            quality = label,
            requestedQuality = maxQuality,
            actualQuality = quality,
            available = available,
        )
    }

    private fun fetchFallbackCandidates(url: String, transport: OkHttpClient): List<Candidate> {
        val req = Request.Builder().url(url).header("Accept", "application/json").get().build()
        return runCatching {
            RequestScope.execute(transport.newCall(req)) { response ->
                if (!response.isSuccessful) return@execute emptyList()
                val body = response.body?.string().orEmpty()
                val data = JSONObject(body).optJSONObject("video_info")?.optJSONObject("data")
                    ?: return@execute emptyList()
                parseCandidates(data)
            }
        }.getOrDefault(emptyList())
    }

    /** 去掉 fallback_api 上强制下发 ByteVC2 的 encode_user_tag 与 force_fids 参数（不破坏签名）。 */
    private fun withoutVcubeTags(fallback: String): String {
        val parsed = fallback.toHttpUrlOrNull() ?: return fallback
        val builder = parsed.newBuilder()
        var changed = false
        for (name in listOf("encode_user_tag", "force_fids")) {
            if (parsed.queryParameterValues(name).isNotEmpty()) {
                builder.removeAllQueryParameters(name)
                changed = true
            }
        }
        return if (changed) builder.build().toString() else fallback
    }

    private fun extractFallback(model: JSONObject): String? {
        val raw = model.opt("fallback_api")
        val value = when (raw) {
            is JSONArray -> raw.optString(0)
            else -> objectValue(raw)?.str("fallback_api") ?: (raw as? String).orEmpty()
        }
        return validHttpUrl(value)?.takeIf { it.startsWith("https://") }
    }

    private fun validHttpUrl(raw: String): String? =
        cleanUrl(raw).trim().toHttpUrlOrNull()?.takeIf {
            it.username.isEmpty() && it.password.isEmpty()
        }?.toString()

    private fun parseCandidates(container: JSONObject): List<Candidate> {
        val list = container.opt("video_list")
        val entries: List<Pair<String, JSONObject>> = when (list) {
            is JSONObject -> list.keys().asSequence().mapNotNull { k -> list.optJSONObject(k)?.let { k to it } }.toList()
            is JSONArray -> list.objects().map { "" to it }
            else -> emptyList()
        }
        val seed = container.str("key_seed").takeIf { it.isNotEmpty() }?.let(::decode64)
        return entries.mapNotNull { (keyName, entry) ->
            runCatching {
                val meta = entry.optJSONObject("video_meta")
                val codecRaw = listOf(
                    entry.str("codec_type"),
                    entry.str("gear_des_key"),
                    meta?.str("codec_type").orEmpty(),
                ).joinToString(" ").lowercase()
                if (codecRaw.contains("bytevc2") || Regex("(^|[^a-z0-9])bvc2([^a-z0-9]|$)").containsMatchIn(codecRaw)) {
                    return@runCatching null
                }
                val encryption = entry.optJSONObject("encrypt_info")
                val spadeA = encryption?.str("spade_a").orEmpty().ifEmpty { entry.str("spade_a") }
                val key = spadeA.takeIf { it.isNotEmpty() }?.let(MediaCrypto::deriveKey)
                if (encryption != null && key == null && encryption.opt("encrypt") !in listOf(false, 0, "0", "false", null)) {
                    return@runCatching null
                }
                fun decodedUrl(field: String): String? = runCatching {
                    val raw = cleanUrl(entry.str(field))
                    if (raw.isEmpty()) null
                    else validHttpUrl(raw) ?: validHttpUrl(
                        if (seed != null) MediaCrypto.decryptUrl(raw, seed)
                        else String(decode64(raw), Charsets.UTF_8)
                    )
                }.getOrNull()

                val resolved = decodedUrl("main_url")
                    ?: decodedUrl("play_url")
                    ?: decodedUrl("backup_url_1")
                    ?: return@runCatching null

                val quality = qualityFromEntry(entry, meta, keyName)
                val codecLabel = entry.str("codec_type").ifEmpty { meta?.str("codec_type").orEmpty() }
                val isHevc = ContentRepository.isHevcCodec(codecLabel, keyName)
                Candidate(url = resolved, key = key, quality = quality, isHevc = isHevc)
            }.getOrNull()
        }
    }

    private fun qualityFromEntry(entry: JSONObject, meta: JSONObject?, keyName: String): Int {
        val desc = entry.str("quality_desc").ifEmpty { meta?.str("definition").orEmpty() }
        ContentRepository.qualityNumber(desc).takeIf { it > 0 }?.let { return it }
        val width = entry.optInt("vwidth", meta?.optInt("vwidth", 0) ?: 0)
        val height = entry.optInt("vheight", meta?.optInt("vheight", 0) ?: 0)
        if (width > 0 && height > 0) {
            ContentRepository.qualityNumber(minOf(width, height).toString()).takeIf { it > 0 }?.let { return it }
        }
        if (height > 0) ContentRepository.qualityNumber(height.toString()).takeIf { it > 0 }?.let { return it }
        ContentRepository.qualityNumber(entry.str("height")).takeIf { it > 0 }?.let { return it }
        ContentRepository.qualityNumber(entry.str("quality")).takeIf { it > 0 }?.let { return it }
        return ContentRepository.qualityNumber(keyName)
    }
}
