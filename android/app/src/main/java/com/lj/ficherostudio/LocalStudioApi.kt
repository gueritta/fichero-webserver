package com.lj.ficherostudio

import android.content.Context
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * In-process stand-in for the Fichero Studio Node server (`/api/...`), used when the app
 * runs from the bundled `file://` assets (no Node server on the LAN).
 *
 * The studio bundle talks to the server with JSON POST bodies (`/api/assets/image`,
 * `/api/assets/font`, `PUT /api/scene`, ...). `WebViewClient.shouldInterceptRequest`
 * cannot see a request body, so JSON endpoints are answered by a small JS shim
 * (`assets/www/assets/fichero-local-api.js`) that patches `window.fetch` and calls the
 * `@JavascriptInterface` methods below. Binary GETs (`/api/assets/images/<file>`,
 * `/api/assets/fonts/<file>`) are answered in `shouldInterceptRequest` by serving the
 * files this object wrote to `filesDir/fichero-assets/`.
 *
 * Storage layout (mirrors the upstream server.ts semantics):
 *   filesDir/fichero-assets/images/<sha256>.<ext>
 *   filesDir/fichero-assets/fonts/<sha256>.<ext>
 *   filesDir/fichero-assets/meta.json    { "<hash>": { id,path,kind,originalName,mimeType,size,hash,ext,createdAt } }
 *   filesDir/fichero-assets/scene.json   the saved scene object
 */
object LocalStudioApi {

    private const val DIR = "fichero-assets"
    private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
    private const val MAX_FONT_BYTES = 5 * 1024 * 1024
    private const val MAX_SCENE_BYTES = 4 * 1024 * 1024
    private const val MAX_WIDTH_MM = 50
    private const val MAX_WIDTH_DOTS = 1648
    private const val DOTS_PER_MM = MAX_WIDTH_DOTS / MAX_WIDTH_MM
    private val SAFE_FILENAME = Regex("^[a-f0-9]{64}\\.(png|jpg|jpeg|webp|gif|ttf|otf|woff2)$")
    private val HASH_RE = Regex("^[a-f0-9]{64}$")

    private fun root(ctx: Context): File = File(ctx.filesDir, DIR).apply { mkdirs() }
    fun imagesDir(ctx: Context): File = File(root(ctx), "images").apply { mkdirs() }
    fun fontsDir(ctx: Context): File = File(root(ctx), "fonts").apply { mkdirs() }
    private fun metaFile(ctx: Context): File = File(root(ctx), "meta.json")
    private fun sceneFile(ctx: Context): File = File(root(ctx), "scene.json")

    private fun readMeta(ctx: Context): JSONObject = try {
        val f = metaFile(ctx)
        if (f.exists()) JSONObject(f.readText()) else JSONObject()
    } catch (e: Exception) { JSONObject() }

    private fun writeMeta(ctx: Context, meta: JSONObject) {
        try { metaFile(ctx).writeText(meta.toString()) } catch (_: Exception) {}
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // ---- sniffing (same rules as upstream server.ts) -------------------

    private fun sniffImage(b: ByteArray): Pair<String, String>? {
        if (b.size < 12) return null
        if (b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4e.toByte() && b[3] == 0x47.toByte()) return "png" to "image/png"
        if (b[0] == 0xff.toByte() && b[1] == 0xd8.toByte() && b[2] == 0xff.toByte()) return "jpg" to "image/jpeg"
        if (b[0] == 0x47.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte() && b[3] == 0x38.toByte()) return "gif" to "image/gif"
        if (String(b, 0, 4, Charsets.US_ASCII) == "RIFF" && String(b, 8, 4, Charsets.US_ASCII) == "WEBP") return "webp" to "image/webp"
        return null
    }

    private fun sniffFont(b: ByteArray): Pair<String, String>? {
        if (b.size < 12) return null
        if (b[0] == 0x77.toByte() && b[1] == 0x4f.toByte() && b[2] == 0x46.toByte() && b[3] == 0x32.toByte()) return "woff2" to "font/woff2"
        if (b[0] == 0x4f.toByte() && b[1] == 0x54.toByte() && b[2] == 0x54.toByte() && b[3] == 0x4f.toByte()) return "otf" to "font/otf"
        val sig = String(b, 0, 4, Charsets.US_ASCII)
        if ((b[0] == 0.toByte() && b[1] == 1.toByte() && b[2] == 0.toByte() && b[3] == 0.toByte()) || sig == "true" || sig == "typ1") {
            return "ttf" to "font/ttf"
        }
        return null
    }

    private fun decodeDataUrl(s: String): ByteArray? {
        val i = s.indexOf(',')
        val b64 = if (i >= 0 && s.startsWith("data:")) s.substring(i + 1) else s
        return try { android.util.Base64.decode(b64.trim(), android.util.Base64.DEFAULT) } catch (e: Exception) { null }
    }

    // ---- uploads -------------------------------------------------------

    @JavascriptInterface
    fun saveAsset(kind: String, originalName: String, mimeType: String, dataBase64: String): String {
        return try {
            val ctx = AppContextHolder.ctx ?: return jsonError("no context")
            val bytes = decodeDataUrl(dataBase64) ?: return jsonError("Empty or invalid payload.")
            if (bytes.isEmpty()) return jsonError("Empty or invalid payload.")
            if (kind == "image") {
                if (bytes.size > MAX_IMAGE_BYTES) return jsonError("Image exceeds the 8 MB upload limit.")
                val fmt = sniffImage(bytes) ?: return jsonError("Unsupported image format. Upload a valid PNG, JPEG, WebP, or GIF file.")
                return store(ctx, "image", bytes, fmt.first, fmt.second, originalName)
            } else {
                if (bytes.size > MAX_FONT_BYTES) return jsonError("Font exceeds the 5 MB upload limit.")
                val fmt = sniffFont(bytes) ?: return jsonError("Unsupported font extension. Upload a .ttf, .otf, or .woff2 file.")
                return store(ctx, "font", bytes, fmt.first, fmt.second, originalName)
            }
        } catch (e: Exception) { jsonError(e.message ?: "upload failed") }
    }

    private fun store(ctx: Context, kind: String, bytes: ByteArray, ext: String, mime: String, originalName: String): String {
        val hash = sha256(bytes)
        val filename = "$hash.$ext"
        val dir = if (kind == "image") imagesDir(ctx) else fontsDir(ctx)
        val target = File(dir, filename)
        val dedup = target.exists()
        if (!dedup) target.writeBytes(bytes)
        val path = "assets/${if (kind == "image") "images" else "fonts"}/$filename"
        val meta = readMeta(ctx)
        val e = JSONObject()
        e.put("id", hash); e.put("path", path); e.put("kind", kind)
        e.put("originalName", originalName.ifBlank { "upload" })
        e.put("mimeType", mime); e.put("size", bytes.size); e.put("hash", hash); e.put("ext", ext)
        e.put("createdAt", System.currentTimeMillis())
        meta.put(hash, e)
        writeMeta(ctx, meta)
        val out = JSONObject(e.toString())
        out.put("url", "/api/$path")
        out.put("deduplicated", dedup)
        return out.toString()
    }

    // ---- listing / gc ---------------------------------------------------

    private fun referencedIds(scene: JSONObject?): Set<String> {
        val refs = HashSet<String>()
        val els = scene?.optJSONArray("elements") ?: return refs
        for (i in 0 until els.length()) {
            val el = els.optJSONObject(i) ?: continue
            val a = el.optJSONObject("asset")
            a?.optString("id")?.let { if (HASH_RE.matches(it)) refs.add(it) }
            a?.optString("path")?.let { p ->
                val f = p.substringAfterLast('/')
                if (f.length >= 64) refs.add(f.substring(0, 64))
            }
            el.optJSONObject("font")?.optString("assetId")?.let { if (HASH_RE.matches(it)) refs.add(it) }
        }
        return refs
    }

    private fun readScene(ctx: Context): JSONObject? = try {
        val f = sceneFile(ctx)
        if (f.exists()) JSONObject(f.readText()) else null
    } catch (e: Exception) { null }

    private fun missingAssets(ctx: Context, scene: JSONObject?): JSONArray {
        val out = JSONArray()
        val els = scene?.optJSONArray("elements") ?: return out
        for (i in 0 until els.length()) {
            val el = els.optJSONObject(i) ?: continue
            val id = el.optString("id", "unknown")
            val a = el.optJSONObject("asset")
            if (a != null) {
                val p = a.optString("path")
                if (p.isNotEmpty() && a.optString("kind") != "markdown" && a.optString("kind") != "svg") {
                    val name = p.substringAfterLast('/')
                    val dir = if (p.contains("/fonts/")) fontsDir(ctx) else imagesDir(ctx)
                    if (!SAFE_FILENAME.matches(name) || !File(dir, name).exists()) {
                        out.put(JSONObject().put("elementId", id).put("field", "asset")
                            .put("assetId", a.optString("id")).put("path", p)
                            .put("kind", a.optString("kind", "image")))
                    }
                }
            }
            val font = el.optJSONObject("font")
            if (font != null) {
                val p = font.optString("path")
                if (p.isNotEmpty() && !File(fontsDir(ctx), p.substringAfterLast('/')).exists()) {
                    out.put(JSONObject().put("elementId", id).put("field", "font")
                        .put("assetId", font.optString("assetId")).put("path", p).put("kind", "font"))
                }
            }
        }
        return out
    }

    @JavascriptInterface
    fun listAssets(): String {
        return try {
            val ctx = AppContextHolder.ctx ?: return jsonError("no context")
            val meta = readMeta(ctx)
            val refs = referencedIds(readScene(ctx))
            val items = ArrayList<JSONObject>()
            for ((dir, kind, folder) in listOf(Triple(imagesDir(ctx), "image", "images"), Triple(fontsDir(ctx), "font", "fonts"))) {
                for (f in dir.listFiles() ?: emptyArray()) {
                    if (!SAFE_FILENAME.matches(f.name)) continue
                    val hash = f.name.substring(0, 64)
                    val m = meta.optJSONObject(hash)
                    val ext = f.name.substringAfterLast('.')
                    val it = JSONObject()
                    it.put("id", hash)
                    it.put("path", "assets/$folder/${f.name}")
                    it.put("url", "/api/assets/$folder/${f.name}")
                    it.put("kind", kind)
                    it.put("originalName", m?.optString("originalName") ?: f.name)
                    it.put("mimeType", m?.optString("mimeType") ?: mimeForExt(ext))
                    it.put("size", f.length())
                    it.put("hash", hash)
                    it.put("ext", ext)
                    it.put("createdAt", m?.optLong("createdAt") ?: f.lastModified())
                    it.put("referenced", refs.contains(hash))
                    items.add(it)
                }
            }
            val arr = JSONArray()
            for (it in items) arr.put(it)
            val out = JSONObject()
            out.put("assets", arr)
            out.put("totalBytes", items.sumOf { it.optLong("size") })
            out.put("unreferencedCount", items.count { !it.optBoolean("referenced") })
            out.toString()
        } catch (e: Exception) { jsonError(e.message ?: "list failed") }
    }

    @JavascriptInterface
    fun gcAssets(keepIdsJson: String): String {
        return try {
            val ctx = AppContextHolder.ctx ?: return jsonError("no context")
            val keep = HashSet<String>()
            try {
                val arr = JSONArray(keepIdsJson)
                for (i in 0 until arr.length()) arr.optString(i).let { if (HASH_RE.matches(it)) keep.add(it) }
            } catch (_: Exception) {}
            val active = HashSet(referencedIds(readScene(ctx)))
            active.addAll(keep)
            val meta = readMeta(ctx)
            var deleted = 0; var freed = 0L
            for (dir in listOf(imagesDir(ctx), fontsDir(ctx))) {
                for (f in dir.listFiles() ?: emptyArray()) {
                    if (!SAFE_FILENAME.matches(f.name)) continue
                    val hash = f.name.substring(0, 64)
                    if (active.contains(hash)) continue
                    freed += f.length()
                    if (f.delete()) { deleted++; meta.remove(hash) }
                }
            }
            writeMeta(ctx, meta)
            JSONObject().put("deleted", deleted).put("freedBytes", freed).toString()
        } catch (e: Exception) { jsonError(e.message ?: "gc failed") }
    }

    // ---- scene ----------------------------------------------------------

    @JavascriptInterface
    fun loadScene(): String {
        return try {
            val ctx = AppContextHolder.ctx ?: return jsonError("no context")
            val scene = readScene(ctx)
            val out = JSONObject()
            if (scene == null) { out.put("scene", JSONObject.NULL) } else out.put("scene", scene)
            out.put("missingAssets", missingAssets(ctx, scene))
            out.toString()
        } catch (e: Exception) { jsonError(e.message ?: "load scene failed") }
    }

    @JavascriptInterface
    fun saveScene(sceneJson: String): String {
        return try {
            val ctx = AppContextHolder.ctx ?: return jsonError("no context")
            val scene = JSONObject(sceneJson)
            if (!scene.has("elements") || !scene.has("label")) return jsonError("Invalid scene JSON payload.")
            val cleaned = stripBlobs(scene)
            val json = cleaned.toString()
            if (json.toByteArray().size > MAX_SCENE_BYTES) return jsonError("Scene JSON exceeds 4 MB limit.")
            sceneFile(ctx).writeText(json)
            val out = JSONObject()
            out.put("ok", true)
            out.put("savedAt", System.currentTimeMillis())
            out.put("elementCount", cleaned.optJSONArray("elements")?.length() ?: 0)
            out.put("missingAssets", missingAssets(ctx, cleaned))
            out.toString()
        } catch (e: Exception) { jsonError(e.message ?: "save scene failed") }
    }

    /** Remove huge base64 data URLs when the element is backed by a managed asset. */
    private fun stripBlobs(scene: JSONObject): JSONObject {
        val copy = JSONObject(scene.toString())
        val els = copy.optJSONArray("elements") ?: return copy
        for (i in 0 until els.length()) {
            val el = els.optJSONObject(i) ?: continue
            if (el.optString("type") == "image") {
                val p = el.optJSONObject("asset")?.optString("path") ?: ""
                if (p.startsWith("assets/images/")) el.put("src", "/api/$p")
            }
        }
        return copy
    }

    // ---- preview (validation-only, like upstream) ----------------------

    @JavascriptInterface
    fun preview(sceneJson: String, previewSeq: Int): String {
        return try {
            val ctx = AppContextHolder.ctx ?: return jsonError("no context")
            val scene = JSONObject(sceneJson)
            val label = scene.optJSONObject("label") ?: return jsonError("Invalid scene payload.")
            val wMm = (label.optDouble("w", 50.0)).coerceIn(10.0, MAX_WIDTH_MM.toDouble())
            val hMm = (label.optDouble("h", 40.0)).coerceIn(10.0, 200.0)
            val out = JSONObject()
            out.put("ok", true)
            out.put("previewSeq", previewSeq)
            out.put("widthMm", wMm)
            out.put("heightMm", hMm)
            out.put("widthDots", minOf(MAX_WIDTH_DOTS.toLong(), Math.round(wMm * DOTS_PER_MM)))
            out.put("heightDots", Math.round(hMm * DOTS_PER_MM))
            out.put("dotsPerMm", DOTS_PER_MM)
            out.put("elementCount", scene.optJSONArray("elements")?.length() ?: 0)
            out.put("missingAssets", missingAssets(ctx, scene))
            out.put("resolvedAt", System.currentTimeMillis())
            out.toString()
        } catch (e: Exception) { jsonError(e.message ?: "preview failed") }
    }

    // ---- helpers --------------------------------------------------------

    private fun mimeForExt(ext: String): String = when (ext.lowercase()) {
        "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "webp" -> "image/webp"
        "gif" -> "image/gif"; "woff2" -> "font/woff2"; "otf" -> "font/otf"; "ttf" -> "font/ttf"
        else -> "application/octet-stream"
    }

    private fun jsonError(msg: String): String = JSONObject().put("error", msg).toString()

    /** Resolve an `/api/assets/<kind>/<file>` path to a stored file (null if invalid/missing). */
    fun resolveAssetFile(ctx: Context, path: String): File? {
        val seg = path.trim('/').split('/')
        if (seg.size < 4) return null
        val kind = seg[seg.size - 2]
        val name = seg[seg.size - 1]
        if (kind != "images" && kind != "fonts") return null
        if (!SAFE_FILENAME.matches(name)) return null
        val dir = if (kind == "images") imagesDir(ctx) else fontsDir(ctx)
        val f = File(dir, name)
        return if (f.exists()) f else null
    }

    fun mimeFor(name: String): String = mimeForExt(name.substringAfterLast('.'))

    /**
     * Bytes of a stored asset as a base64 data URL (used by the fetch shim when the page
     * fetches `/api/assets/images/...` via fetch() instead of an <img src>).
     * Returns "" when the file does not exist.
     */
    @JavascriptInterface
    fun readAssetDataUrl(path: String): String {
        return try {
            val ctx = AppContextHolder.ctx ?: return ""
            val f = resolveAssetFile(ctx, path) ?: return ""
            val b64 = android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP)
            "data:${mimeFor(f.name)};base64,$b64"
        } catch (e: Exception) { "" }
    }

    // ---- catalogue (vendor templates/fonts/stickers/manuals) -----------
    //
    // Mirrors the upstream server.ts catalogue routes: the vendor catalogue lives in the
    // scraper's SQLite cache (one table per endpoint, `key, raw` where `raw` is the API
    // envelope holding `data.rows`). On the phone there is no `~/rea-data`; the cache is
    // looked for under filesDir/fichero-assets/catalogue/:
    //     fichero.sqlite3        (same schema as the scraper writes)
    //     assets/               (downloaded previews, optional)
    // The DB is optional: when absent every endpoint still answers with empty results and
    // `/api/catalogue` reports available=false (the Catalogue panel shows its hint).

    private fun catalogueDir(ctx: Context): File = File(root(ctx), "catalogue").apply { mkdirs() }
    fun catalogueDbFile(ctx: Context): File = File(catalogueDir(ctx), "fichero.sqlite3")
    fun catalogueAssetsDir(ctx: Context): File = File(catalogueDir(ctx), "assets")

    /** True when a scraper SQLite cache is present on the device. */
    @JavascriptInterface
    fun catalogueAvailable(): Boolean = try {
        val ctx = AppContextHolder.ctx ?: return false
        catalogueDbFile(ctx).exists()
    } catch (e: Exception) { false }

    /**
     * Rows of one catalogue table, parsed like server.ts's `catalogueRows()`:
     * SELECT raw FROM "<table>", JSON.parse, then take `data` (array) or `data.rows`.
     * Returns [] if the DB or table is missing / unreadable.
     */
    private fun catalogueRows(ctx: Context, table: String): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        val dbFile = catalogueDbFile(ctx)
        if (!dbFile.exists()) return out
        var db: android.database.sqlite.SQLiteDatabase? = null
        try {
            // openDatabase loses the read-only flag on Android, but we never write here.
            db = android.database.sqlite.SQLiteDatabase.openDatabase(
                dbFile.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY
            )
            // Table names come only from our own callers (fixed literals), never from JS.
            db.rawQuery("SELECT raw FROM \"$table\"", null).use { c ->
                while (c.moveToNext()) {
                    val raw = c.getString(0) ?: continue
                    try {
                        val p = JSONObject(raw)
                        val d = p.opt("data")
                        val list: JSONArray? = when {
                            d is JSONArray -> d
                            d is JSONObject -> d.optJSONArray("rows")
                            else -> null
                        }
                        if (list != null) {
                            for (i in 0 until list.length()) {
                                val item = list.optJSONObject(i)
                                if (item != null) out.add(item)
                            }
                        }
                    } catch (_: Exception) { /* skip a bad row */ }
                }
            }
        } catch (_: Exception) {
            return out
        } finally {
            try { db?.close() } catch (_: Exception) {}
        }
        return out
    }

    /**
     * GET /api/catalogue/templates?q=…&page=…&per=…
     * Returns { total, page, per, rows } — same shape as server.ts.
     */
    @JavascriptInterface
    fun catalogueTemplates(q: String, page: Int, per: Int): String {
        return try {
            val ctx = AppContextHolder.ctx ?: return jsonError("no context")
            val query = q.trim().lowercase()
            val pg = if (page < 1) 1 else page
            val pr = per.coerceIn(1, 200).let { if (it == 0) 60 else it }
            var rows = catalogueRows(ctx, "flutter_templates")
            if (query.isNotEmpty()) {
                rows = rows.filter {
                    it.optString("name").lowercase().contains(query) ||
                        it.optString("id").lowercase().contains(query)
                }
            }
            val total = rows.size
            val from = (pg - 1) * pr
            val slice = if (from >= total) emptyList() else rows.subList(from, minOf(from + pr, total))
            val arr = JSONArray()
            for (r in slice) arr.put(r)
            JSONObject().put("total", total).put("page", pg).put("per", pr).put("rows", arr).toString()
        } catch (e: Exception) { jsonError(e.message ?: "catalogue templates failed") }
    }

    /** GET /api/catalogue/fonts → { fonts: [{ id, name, cover, file }] } */
    @JavascriptInterface
    fun catalogueFonts(): String {
        return try {
            val ctx = AppContextHolder.ctx ?: return jsonError("no context")
            val arr = JSONArray()
            for (r in catalogueRows(ctx, "typefaces")) {
                val media = r.optJSONObject("media")
                arr.put(JSONObject()
                    .put("id", r.opt("id") ?: JSONObject.NULL)
                    .put("name", r.opt("name") ?: JSONObject.NULL)
                    .put("cover", media?.opt("cover") ?: JSONObject.NULL)
                    .put("file", media?.opt("files") ?: JSONObject.NULL))
            }
            JSONObject().put("fonts", arr).toString()
        } catch (e: Exception) { jsonError(e.message ?: "catalogue fonts failed") }
    }

    /** GET /api/catalogue/stickers → { packs: [{ name, items: [cover…] }] } */
    @JavascriptInterface
    fun catalogueStickers(): String {
        return try {
            val ctx = AppContextHolder.ctx ?: return jsonError("no context")
            val packs = JSONArray()
            for (p in catalogueRows(ctx, "stickers")) {
                val items = JSONArray()
                val labels = p.optJSONArray("stickerlabel")
                if (labels != null) {
                    for (i in 0 until labels.length()) {
                        val cover = labels.optJSONObject(i)?.optJSONObject("media")?.opt("cover")
                        if (cover != null && cover != JSONObject.NULL) items.put(cover)
                    }
                }
                packs.put(JSONObject().put("name", p.opt("name") ?: JSONObject.NULL).put("items", items))
            }
            JSONObject().put("packs", packs).toString()
        } catch (e: Exception) { jsonError(e.message ?: "catalogue stickers failed") }
    }

    /** GET /api/catalogue/manuals → { manuals: [{ id, title, type, lang, file }] } */
    @JavascriptInterface
    fun catalogueManuals(): String {
        return try {
            val ctx = AppContextHolder.ctx ?: return jsonError("no context")
            val arr = JSONArray()
            for (r in catalogueRows(ctx, "manuals")) {
                arr.put(JSONObject()
                    .put("id", r.opt("id") ?: JSONObject.NULL)
                    .put("title", r.opt("title") ?: JSONObject.NULL)
                    .put("type", r.opt("type") ?: JSONObject.NULL)
                    .put("lang", r.opt("lang") ?: JSONObject.NULL)
                    .put("file", r.opt("manualFile") ?: JSONObject.NULL))
            }
            JSONObject().put("manuals", arr).toString()
        } catch (e: Exception) { jsonError(e.message ?: "catalogue manuals failed") }
    }

    // ---- /api/proxy (hot-link-blocked vendor images) -------------------
    //
    // Upstream restricts the proxy to https luckjingle.com URLs and returns the image
    // bytes. Same contract here. Two paths:
    //   1. local cache: if the URL is in the scraper's `_assets` table, serve that file
    //      (no network, works offline);
    //   2. otherwise fetch over HTTP(S) (INTERNET permission is already in the manifest).
    // Called from shouldInterceptRequest (background thread), so blocking I/O is fine.

    data class ProxyResult(val bytes: ByteArray, val mime: String, val status: Int, val error: String?)

    /** Resolve the local scraper asset file for a URL (via the _assets table), if any. */
    private fun catalogueAssetFile(ctx: Context, url: String): File? {
        val dbFile = catalogueDbFile(ctx)
        if (!dbFile.exists()) return null
        var db: android.database.sqlite.SQLiteDatabase? = null
        try {
            db = android.database.sqlite.SQLiteDatabase.openDatabase(
                dbFile.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY
            )
            db.rawQuery("SELECT file FROM \"_assets\" WHERE url=?", arrayOf(url)).use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0) ?: return null
                    // scraper stores a bare filename under assets/
                    val f = File(catalogueAssetsDir(ctx), File(name).name)
                    if (f.exists()) return f
                }
            }
        } catch (_: Exception) {
        } finally {
            try { db?.close() } catch (_: Exception) {}
        }
        return null
    }

    /**
     * GET /api/proxy?url=…  — only https://…luckjingle.com URLs (same gate as server.ts).
     * Returns bytes + mime, or an error JSON with a status code.
     */
    fun proxyFetch(url: String): Array<Any?> {
        if (!url.startsWith("https://") || !url.contains("luckjingle.com")) {
            return arrayOf<Any?>("", "application/json", 400, "{\"error\":\"only luckjingle https URLs\"}")
        }
        val ctx = AppContextHolder.ctx
        // 1) local cache first (offline, no network)
        if (ctx != null) {
            val cached = catalogueAssetFile(ctx, url)
            if (cached != null) {
                val cachedBytes: ByteArray? = try { cached.readBytes() } catch (_: Exception) { null }
                if (cachedBytes != null) {
                    return arrayOf<Any?>(cachedBytes, mimeFor(cached.name), 200, null)
                }
            }
        }
        // 2) network fetch
        return try {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "FicheroStudio/1.0")
            conn.instanceFollowRedirects = true
            try {
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
                val ctype = conn.contentType?.substringBefore(';')?.trim().orEmpty().ifEmpty {
                    val ext = url.lowercase().substringBefore('?').substringAfterLast('.')
                    when (ext) {
                        "jpg", "jpeg" -> "image/jpeg"
                        "svg" -> "image/svg+xml"
                        "pdf" -> "application/pdf"
                        else -> "image/png"
                    }
                }
                if (status in 200..299) arrayOf<Any?>(bytes, ctype, status, null)
                else arrayOf<Any?>(bytes, ctype, status, "{\"error\":\"upstream $status\"}")
            } finally {
                try { conn.disconnect() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            arrayOf<Any?>(ByteArray(0), "application/json", 502, "{\"error\":\"proxy fetch failed\"}")
        }
    }
}

/** Holds the application context for the JS-interface objects (set in MainActivity.onCreate). */
object AppContextHolder {
    @Volatile var ctx: Context? = null
}
