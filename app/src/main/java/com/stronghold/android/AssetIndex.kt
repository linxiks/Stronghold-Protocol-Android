package com.stronghold.android

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

internal enum class AssetKind { PNG, MP3, FONT, ATLAS, SKEL, OTHER }

/**
 * 上游 data/assets.json 引用的一个 `/assets/<rel>` 文件。
 * [urls] 为上游 tools/fetch-assets.mjs 使用的原始下载地址（已百分号编码，按优先级排列）；
 * [bytes] 为上游账本记录的源文件大小（atlas 为改写前的大小），未知时为 null。
 */
internal data class AssetFile(
    val rel: String,
    val urls: List<String>,
    val kind: AssetKind,
    val bytes: Long?,
    val pma: Boolean,
)

/** APK 内 assets/asset-index.json：构建时由 tools/build-asset-index.mjs 生成。 */
internal class AssetIndex(val manifestHash: String, val files: List<AssetFile>) {
    val byRel: Map<String, AssetFile> = files.associateBy { it.rel }
    val totalBytes: Long = files.sumOf { it.bytes ?: 0L }

    // 只允许覆盖已有网络资源的地址。文件路径、类型、内联内容和大小始终由 APK 决定。
    private fun applySources(changes: JSONObject): AssetIndex {
        val updated = files.map { file ->
            if (!changes.has(file.rel)) return@map file
            val array = changes.getJSONArray(file.rel)
            require(array.length() > 0 && !file.urls.first().startsWith("data:"))
            val urls = List(array.length()) { i ->
                val url = array.getString(i)
                val uri = URI(url)
                require(uri.scheme == "https" && uri.rawAuthority in setOf(
                    "raw.githubusercontent.com", "cdn.jsdelivr.net", "web.hycdn.cn"
                )) { "不支持的资源地址：$url" }
                url
            }
            file.copy(urls = urls)
        }
        return AssetIndex(manifestHash, updated)
    }

    companion object {
        private const val FILE_NAME = "asset-index.json"

        @Volatile
        private var cached: AssetIndex? = null

        /** 读取 APK 中的 assets/asset-index.json，进程内只解析一次；解析失败说明构建有误，直接抛出。 */
        fun get(context: Context): AssetIndex {
            cached?.let { return it }
            synchronized(this) {
                cached?.let { return it }
                val text = context.applicationContext.assets.open(FILE_NAME).bufferedReader().use { it.readText() }
                val base = parse(text)
                val patch = patchFile(context, base)
                val current = if (!patch.isFile) base else try {
                    base.applySources(JSONObject(patch.readText()))
                } catch (e: Exception) {
                    Log.w("AssetIndex", "下载地址缓存无法读取，使用内置索引", e)
                    base
                }
                cached = current
                return current
            }
        }

        private fun patchFile(context: Context, base: AssetIndex) =
            File(context.filesDir, "sources-${BuildConfig.UPSTREAM_VERSION}-${base.manifestHash}.json")

        @Synchronized
        fun updateSources(context: Context, text: String): Int {
            val base = context.assets.open(FILE_NAME).bufferedReader().use { parse(it.readText()) }
            val remote = JSONObject(text)
            require(remote.getInt("version") == 1 && remote.getString("manifestHash") == base.manifestHash) {
                "资源索引版本不匹配"
            }
            val files = remote.getJSONArray("files")
            require(files.length() == base.files.size) { "资源清单不完整" }
            val changes = JSONObject()
            for ((i, file) in base.files.withIndex()) {
                val item = files.getJSONObject(i)
                require(item.getString("rel") == file.rel) { "资源清单与本机不一致" }
                val urls = item.getJSONArray("urls")
                if (urls.length() != file.urls.size || file.urls.indices.any { urls.getString(it) != file.urls[it] }) {
                    changes.put(file.rel, urls)
                }
            }
            val next = base.applySources(changes)
            val target = patchFile(context, base)
            val temp = File(context.filesDir, "sources.tmp")
            temp.writeText(changes.toString())
            check(temp.renameTo(target)) { "保存索引失败" }
            cached = next
            return changes.length()
        }

        private fun parse(text: String): AssetIndex {
            val root = JSONObject(text)
            val array = root.getJSONArray("files")
            val files = ArrayList<AssetFile>(array.length())
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val urls = o.getJSONArray("urls")
                files += AssetFile(
                    rel = o.getString("rel"),
                    urls = List(urls.length()) { urls.getString(it) },
                    kind = AssetKind.valueOf(o.getString("kind").uppercase()),
                    bytes = if (o.has("bytes")) o.getLong("bytes") else null,
                    pma = o.optBoolean("pma", false),
                )
            }
            return AssetIndex(root.getString("manifestHash"), files)
        }
    }
}

/** 上游统计页的素材使用 data: URL；在设备上直接解码，不交给 HTTP 下载器。 */
internal fun dataUrlBytes(url: String): ByteArray? {
    if (!url.startsWith("data:")) return null
    val comma = url.indexOf(',')
    if (comma < 0) return null
    val meta = url.substring(5, comma)
    val payload = url.substring(comma + 1)
    return try {
        if (meta.endsWith(";base64", ignoreCase = true)) {
            Base64.getDecoder().decode(payload)
        } else {
            URLDecoder.decode(payload.replace("+", "%2B"), Charsets.UTF_8.name()).toByteArray(Charsets.UTF_8)
        }
    } catch (_: IllegalArgumentException) {
        null
    }
}

private val SAFE_REL = Regex("[A-Za-z0-9._/-]+")

/** 只允许 [A-Za-z0-9._/-]；不得有空段或以 "." 开头的段（挡住 "."、".." 和点文件）。 */
internal fun isSafeAssetRel(rel: String): Boolean =
    SAFE_REL.matches(rel) && rel.split('/').all { it.isNotEmpty() && !it.startsWith('.') }
