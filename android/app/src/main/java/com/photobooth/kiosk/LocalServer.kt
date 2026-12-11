package com.photobooth.kiosk

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tiny HTTP/1.1 server (GET/HEAD only, no dependencies) that serves what guests download:
 *   /d/<sessionId>          the download page
 *   /m/<sessionId>/<file>   photo, live video, gif, originals (supports Range, which iPhones need for video)
 *   /status/<sessionId>     tiny JSON the download page polls while a Live Photo or GIF is still being built
 *   /health, /logo.png
 * Only these read-only public routes exist, so the tunnel exposes nothing else. By default it listens on
 * 127.0.0.1 only, which is all cloudflared needs.
 */
object LocalServer {
    @Volatile var state = "Stopped"
        private set

    private var server: ServerSocket? = null
    private var pool: ExecutorService? = null
    private var appContext: Context? = null

    @Synchronized fun start(ctx: Context) {
        if (server?.isClosed == false) return
        appContext = ctx.applicationContext
        val port = Net.serverPort()
        val lan = Net.serverLan()
        try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(if (lan) null else InetAddress.getByName("127.0.0.1"), port), 64)
            val n = AtomicInteger()
            val ex = Executors.newFixedThreadPool(16) { r -> Thread(r, "http-${n.incrementAndGet()}").apply { isDaemon = true } }
            server = s; pool = ex
            state = "Running on port $port" + if (lan) " (local network allowed)" else ""
            Thread({
                while (!s.isClosed) {
                    try { val c = s.accept(); ex.execute { handle(c) } }
                    catch (_: Exception) { if (s.isClosed) break }
                }
            }, "http-accept").apply { isDaemon = true; start() }
        } catch (e: Exception) {
            state = "Cannot listen on port $port: ${e.message}"
        }
    }

    @Synchronized fun stop() {
        try { server?.close() } catch (_: Exception) { }
        pool?.shutdownNow()
        server = null; pool = null
        state = "Stopped"
    }

    fun restart(ctx: Context) { stop(); start(ctx) }

    // ---------------------------------------------------------------- request handling

    private fun handle(sock: Socket) {
        sock.use {
            try {
                sock.soTimeout = 15_000
                val input = BufferedInputStream(sock.getInputStream())
                val out = BufferedOutputStream(sock.getOutputStream())
                val head = readHead(input) ?: return
                val lines = head.split("\r\n")
                val parts = lines[0].split(" ")
                if (parts.size < 2) { text(out, 400, "Bad request", false); out.flush(); return }
                val method = parts[0]
                val headers = HashMap<String, String>()
                for (l in lines.drop(1)) { val i = l.indexOf(':'); if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim() }
                if (method != "GET" && method != "HEAD") { text(out, 405, "Method not allowed", false); out.flush(); return }
                val target = parts[1]
                route(out, method == "HEAD", target.substringBefore('?'), target.substringAfter('?', ""), headers)
                out.flush()
            } catch (_: Exception) { }
        }
    }

    private fun readHead(i: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (buf.size() < 16_384) {
            val b = i.read()
            if (b < 0) return null
            buf.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) return String(buf.toByteArray(), Charsets.ISO_8859_1)
        }
        return null
    }

    private fun route(out: OutputStream, head: Boolean, path: String, query: String, h: Map<String, String>) {
        when {
            path == "/health" -> text(out, 200, "ok", head)
            path == "/" -> text(out, 200, "Photobooth", head)
            path == "/logo.png" -> logo(out, head)
            path.startsWith("/d/") -> page(out, head, path.removePrefix("/d/").trimEnd('/'))
            path.startsWith("/status/") -> status(out, head, path.removePrefix("/status/").trimEnd('/'))
            path.startsWith("/m/") -> {
                val p = path.removePrefix("/m/").split('/')
                if (p.size == 2) media(out, head, p[0], p[1], query.split('&').contains("dl=1"), h["range"]) else text(out, 404, "Not found", head)
            }
            else -> text(out, 404, "Not found", head)
        }
    }

    // ---------------------------------------------------------------- responses

    private fun reason(code: Int) = when (code) { 200 -> "OK"; 206 -> "Partial Content"; 400 -> "Bad Request"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 416 -> "Range Not Satisfiable"; else -> "Error" }

    private fun header(out: OutputStream, code: Int, type: String, length: Long, extra: Map<String, String> = emptyMap()) {
        val sb = StringBuilder("HTTP/1.1 $code ${reason(code)}\r\n")
        sb.append("Content-Type: $type\r\nContent-Length: $length\r\nConnection: close\r\nX-Content-Type-Options: nosniff\r\n")
        for ((k, v) in extra) sb.append("$k: $v\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun text(out: OutputStream, code: Int, body: String, head: Boolean) = bytes(out, code, "text/plain; charset=utf-8", body.toByteArray(), head)

    private fun bytes(out: OutputStream, code: Int, type: String, body: ByteArray, head: Boolean, extra: Map<String, String> = emptyMap()) {
        header(out, code, type, body.size.toLong(), extra)
        if (!head) out.write(body)
    }

    private fun logo(out: OutputStream, head: Boolean) {
        val b = try { appContext?.assets?.open("logo.png")?.use { it.readBytes() } } catch (_: Exception) { null }
        if (b == null) text(out, 404, "Not found", head)
        else bytes(out, 200, "image/png", b, head, mapOf("Cache-Control" to "public, max-age=86400"))
    }

    private fun page(out: OutputStream, head: Boolean, id: String) {
        if (!Net.isSessionId(id) || !Net.hasSession(id)) {
            bytes(out, 404, "text/html; charset=utf-8", expiredHtml().toByteArray(), head, mapOf("Cache-Control" to "no-store"))
            return
        }
        bytes(out, 200, "text/html; charset=utf-8", pageHtml(id).toByteArray(), head, mapOf("Cache-Control" to "no-store"))
    }

    private fun statusJson(id: String): String {
        val st = Net.outputStates(id); val files = Net.sessionFiles(id)
        return "{\"live\":\"${st["live"] ?: "none"}\",\"gif\":\"${st["gif"] ?: "none"}\"," +
            "\"liveReady\":${"live.mp4" in files},\"gifReady\":${"gif.gif" in files}}"
    }

    private fun status(out: OutputStream, head: Boolean, id: String) {
        if (!Net.isSessionId(id) || !Net.hasSession(id)) { text(out, 404, "Not found", head); return }
        bytes(out, 200, "application/json", statusJson(id).toByteArray(), head, mapOf("Cache-Control" to "no-store"))
    }

    private fun media(out: OutputStream, head: Boolean, id: String, name: String, download: Boolean, range: String?) {
        val f = Net.sessionFile(id, name)
        if (f == null) { text(out, 404, "Not found", head); return }
        val len = f.length()
        val type = when (name.substringAfterLast('.')) { "jpg" -> "image/jpeg"; "gif" -> "image/gif"; "mp4" -> "video/mp4"; else -> "application/octet-stream" }
        var start = 0L; var end = len - 1; var code = 200
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").substringBefore(',').trim()
            val a = spec.substringBefore('-'); val b = spec.substringAfter('-', "")
            if (a.isEmpty()) { val n = b.toLongOrNull() ?: -1L; start = if (n > 0) maxOf(0L, len - n) else len }
            else { start = a.toLongOrNull() ?: len; end = (b.toLongOrNull() ?: (len - 1)).coerceAtMost(len - 1) }
            if (start > end || start >= len) { header(out, 416, "text/plain", 0, mapOf("Content-Range" to "bytes */$len")); return }
            code = 206
        }
        val extra = LinkedHashMap<String, String>()
        extra["Accept-Ranges"] = "bytes"
        extra["Cache-Control"] = "private, max-age=300"
        if (code == 206) extra["Content-Range"] = "bytes $start-$end/$len"
        if (download) extra["Content-Disposition"] = "attachment; filename=\"photobooth-$name\""
        header(out, code, type, end - start + 1, extra)
        if (head) return
        RandomAccessFile(f, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(64 * 1024)
            var left = end - start + 1
            while (left > 0) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                out.write(buf, 0, n); left -= n
            }
        }
    }

    // ---------------------------------------------------------------- pages

    private const val CSS = """
:root{--bg:#e9fdff;--ink:#000e3b;--brand:#a1e3ff;--card:#fff}
@media(prefers-color-scheme:dark){:root{--bg:#07172a;--ink:#eaf6ff;--brand:#2b7fa8;--card:#10263d}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--ink);font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;padding:20px 16px 40px}
main{max-width:640px;margin:0 auto}h2{text-align:center;font-size:26px;margin:8px 0 18px}
.logo{display:block;max-height:56px;margin:0 auto 6px}.card{background:var(--card);border-radius:20px;padding:12px;margin:0 0 18px;box-shadow:0 4px 18px rgba(0,14,59,.10)}
.card img,.card video{display:block;width:100%;border-radius:14px}.card h3{margin:2px 4px 10px;font-size:16px}
.btn{display:block;text-align:center;text-decoration:none;color:#000e3b;background:var(--brand);font-weight:600;border-radius:999px;padding:13px 16px;margin-top:12px}
details{margin:0 0 18px}summary{cursor:pointer;font-weight:600;padding:10px 4px}.grid{display:grid;grid-template-columns:1fr 1fr;gap:10px}
.grid a{font-size:13px;padding:9px 10px}.note{text-align:center;opacity:.7;font-size:13px;margin-top:22px}
.wait{text-align:center;padding:26px 12px}.wait p{margin:0;opacity:.8}
.spin{width:42px;height:42px;margin:6px auto 14px;border-radius:50%;border:4px solid var(--brand);border-top-color:transparent;animation:r 1s linear infinite}
@keyframes r{to{transform:rotate(360deg)}}"""

    private fun shell(title: String, body: String) =
        "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>$title</title><style>$CSS</style></head><body><main><img class=\"logo\" src=\"/logo.png\" alt=\"\" onerror=\"this.style.display='none'\">$body</main></body></html>"

    private fun expiredHtml() = shell("Link expired", "<h2>This link is no longer available</h2><p class=\"note\">The photos for this session have expired or were removed.</p>")

    private fun pageHtml(id: String): String {
        val files = Net.sessionFiles(id)
        val framed = files.filter { Regex("photo(?:[2-5])?\\.jpg").matches(it) }
        val raws = files.filter { Regex("raw[1-9]\\.jpg").matches(it) }
        val sb = StringBuilder("<h2>Your photos</h2>")
        for (f in framed) sb.append("<section class=\"card\"><img src=\"/m/$id/$f\" alt=\"Your photo\"><a class=\"btn\" href=\"/m/$id/$f?dl=1\" download>Download photo</a></section>")
        val st = Net.outputStates(id)
        fun waiting(title: String) = "<section class=\"card wait\"><h3>$title</h3><div class=\"spin\"></div><p>Being prepared. This page updates by itself.</p></section>"
        fun failed(title: String) = "<section class=\"card wait\"><h3>$title</h3><p>This could not be created for this session.</p></section>"
        if ("live.mp4" in files) sb.append("<section class=\"card\"><h3>Live Photo</h3><video src=\"/m/$id/live.mp4\" controls playsinline loop muted autoplay preload=\"metadata\"></video><a class=\"btn\" href=\"/m/$id/live.mp4?dl=1\" download>Download Live Photo</a></section>")
        else if (st["live"] == "pending") sb.append(waiting("Live Photo")) else if (st["live"] == "failed") sb.append(failed("Live Photo"))
        if ("gif.gif" in files) sb.append("<section class=\"card\"><h3>Slideshow GIF</h3><img src=\"/m/$id/gif.gif\" alt=\"Slideshow\"><a class=\"btn\" href=\"/m/$id/gif.gif?dl=1\" download>Download GIF</a></section>")
        else if (st["gif"] == "pending") sb.append(waiting("Slideshow GIF")) else if (st["gif"] == "failed") sb.append(failed("Slideshow GIF"))
        if (raws.isNotEmpty()) {
            sb.append("<details><summary>Original photos</summary><div class=\"grid\">")
            for (f in raws) sb.append("<div class=\"card\"><img loading=\"lazy\" src=\"/m/$id/$f\" alt=\"\"><a class=\"btn\" href=\"/m/$id/$f?dl=1\" download>Download</a></div>")
            sb.append("</div></details>")
        }
        val d = Net.daysLeft(id)
        sb.append("<p class=\"note\">" + (if (d <= 0) "Available until the end of today" else if (d == 1) "Available for 1 more day" else "Available for $d more days") + "</p>")
        if (st.values.any { it == "pending" }) {
            // Reload as soon as something finished or failed. The starting state is embedded, so nothing is missed.
            sb.append("<script>(function(){var first='" + statusJson(id) + "';function tick(){fetch('/status/$id',{cache:'no-store'})" +
                ".then(function(r){return r.text()}).then(function(t){if(t!==first)location.reload()}).catch(function(){})}" +
                "setInterval(tick,3000)})()</script>")
        }
        return shell("Your photos", sb.toString())
    }
}
