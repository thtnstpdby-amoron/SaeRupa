package com.photobooth.kiosk

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.security.SecureRandom

/**
 * Local data and configuration.
 *
 * The tablet is the host now: events, frames and photo sessions all live here, [LocalServer] serves the
 * download page and [Tunnel] exposes it. The desktop app is only a print endpoint (see [print]).
 */
object Net {
    private lateinit var p: SharedPreferences
    lateinit var dir: File
        private set

    const val DEFAULT_PORT = 5080
    private const val MIN_FREE_BYTES = 500_000_000L
    private const val DAY_MS = 86_400_000L

    private val sessionName = Regex("[A-Za-z0-9_-]{8,80}")
    private val resultFile = Regex("(?:photo(?:[2-5])?|raw[1-9]|thumb)\\.jpg|gif\\.gif|live\\.mp4")
    private val lock = Any()
    private val printLock = Any()
    @Volatile private var initialized = false

    fun init(c: Context) {
        p = c.getSharedPreferences("pb", 0)
        dir = c.filesDir
        File(dir, "img").mkdirs()
        // Earlier builds kept sessions in "q" (upload queue). They are plain sessions now.
        val old = File(dir, "q")
        if (old.isDirectory && !sessionsRoot().exists()) old.renameTo(sessionsRoot())
        sessionsRoot().mkdirs()
        File(dir, "host_cache").deleteRecursively()
        // Only once per process: ServerService also calls init, and must not fail jobs that are running right now.
        if (!initialized) { initialized = true; failStaleOutputs() }
        // Forget what only the old desktop-host design used.
        p.edit().remove("tok").remove("dev").remove("srv").remove("cur").remove("off").remove("dirty")
            .remove("pimg").remove("manual").remove("lanaddrs").remove("mode").apply()
    }

    fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }
    fun rid() = hex(ByteArray(16).also { SecureRandom().nextBytes(it) }).lowercase()
    fun now() = System.currentTimeMillis()
    fun imgFile(n: String) = File(File(dir, "img"), n)
    fun camMode() = p.getString("cam", "auto")!!
    fun setCam(m: String) { p.edit().putString("cam", m).apply() }

    // ---- camera orientation: some cameras (many USB webcams) deliver an already mirrored image.
    // The flip is stored per physical camera and combined with the guest's own mirror button.
    fun flipFor(cameraKey: String): Boolean = cameraKey.isNotBlank() && p.getBoolean("flip_$cameraKey", true)
    fun setFlip(cameraKey: String, on: Boolean) { if (cameraKey.isNotBlank()) p.edit().putBoolean("flip_$cameraKey", on).apply() }

    // ---- server configuration ----
    fun publicUrl() = p.getString("pub", "")!!
    fun tunnelToken() = p.getString("ttok", "")!!
    fun serverPort() = p.getInt("sport", DEFAULT_PORT)
    fun serverLan() = p.getBoolean("slan", false)
    fun printerAddr() = p.getString("printer", "")!!
    fun printerKey() = p.getString("pkey", "")!!
    fun isConfigured() = publicUrl().isNotBlank() && tunnelToken().isNotBlank()

    fun saveServerConfig(url: String, token: String, port: Int, lan: Boolean, printer: String, printerKey: String) {
        p.edit().putString("pub", url).putString("ttok", token).putInt("sport", port).putBoolean("slan", lan)
            .putString("printer", printer).putString("pkey", printerKey).apply()
    }
    fun resetServerConfig() { p.edit().remove("ttok").remove("sport").remove("slan").remove("printer").remove("pkey").apply() }

    /** The public link is always https (Cloudflare terminates TLS), whatever the person typed. */
    fun normPublicUrl(raw: String): String {
        val host = raw.trim().trimEnd('/').replace(Regex("^[a-zA-Z]+://"), "")
        return if (host.isEmpty()) "" else "https://$host"
    }
    /** Print host on the local network. A bare IP gets http:// and the default port. */
    fun normPrinter(raw: String): String {
        var x = raw.trim().trimEnd('/')
        if (x.isEmpty()) return ""
        if (!x.contains("://")) x = "http://$x"
        if (Regex("^http://[0-9.]+$").matches(x)) x += ":$DEFAULT_PORT"
        return x
    }

    /** Finds a desktop print host that answers the UDP discovery broadcast. */
    fun discover(): List<String> {
        val out = ArrayList<String>()
        try {
            DatagramSocket().use { s ->
                s.broadcast = true; s.soTimeout = 400
                val msg = "PHOTOBOOTH_DISCOVER".toByteArray(); val targets = HashSet<String>(); targets.add("255.255.255.255")
                for (ni in NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()) for (ia in ni.interfaceAddresses) { val bc = ia.broadcast; if (bc != null) targets.add(bc.hostAddress ?: "") }
                for (t in targets) if (t != "") try { s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(t), 5081)) } catch (_: Exception) { }
                val end = System.currentTimeMillis() + 1200
                while (System.currentTimeMillis() < end) {
                    try {
                        val pk = DatagramPacket(ByteArray(512), 512); s.receive(pk)
                        val j = JSONObject(String(pk.data, 0, pk.length))
                        if (j.optString("app") == "photobooth") out.add("http://${pk.address.hostAddress}:${j.optInt("port", DEFAULT_PORT)}")
                    } catch (_: SocketTimeoutException) { }
                }
            }
        } catch (_: Exception) { }
        return out.distinct()
    }

    // ---- events (stored on this tablet only) ----
    private fun evMap() = JSONObject(p.getString("evs", "{}")!!)
    fun events(): List<JSONObject> = synchronized(lock) {
        val o = evMap()
        o.keys().asSequence().map { o.getJSONObject(it) }.filter { !it.optBoolean("deleted") }.sortedBy { it.optString("name") }.toList()
    }
    fun event(id: String): JSONObject? = synchronized(lock) { evMap().optJSONObject(id) }
    fun saveEvent(e: JSONObject) {
        synchronized(lock) {
            e.put("updated", now())
            val o = evMap(); o.put(e.getString("id"), e)
            p.edit().putString("evs", o.toString()).apply()
        }
    }
    // A brand-new event that is NOT stored yet: the editor stores it only when Save is pressed.
    fun newEventDraft(): JSONObject = JSONObject().put("id", rid()).put("name", "New event").put("theme", JSONObject())
        .put("frames", JSONArray()).put("countdown", 3).put("retention", 10).put("copies", 1).put("created", now())

    /** Deletes the event, its frames and every photo session that belongs to it. */
    fun deleteEvent(id: String) {
        synchronized(lock) {
            val o = evMap()
            if (o.has(id)) { o.remove(id); p.edit().putString("evs", o.toString()).apply() }
        }
        for (s in localSessions(id)) removeSession(s.getString("id"))
        pruneImages()
    }

    /** Removes frame/theme image files that no stored event refers to any more. */
    fun pruneImages() {
        val used = HashSet<String>()
        synchronized(lock) {
            val o = evMap()
            for (k in o.keys()) {
                val e = o.getJSONObject(k)
                val fr = e.optJSONArray("frames")
                if (fr != null) for (i in 0 until fr.length()) used.add("f_" + fr.getJSONObject(i).optString("id"))
                val t = e.optJSONObject("theme")?.optString("image") ?: ""
                if (t != "") used.add("t_$t")
            }
        }
        for (f in File(dir, "img").listFiles() ?: emptyArray()) {
            if ((f.name.startsWith("f_") || f.name.startsWith("t_")) && f.name !in used) f.delete()
        }
    }

    // ---- photo sessions (files/sessions/<id>/...) ----
    fun sessionsRoot() = File(dir, "sessions")
    fun sessionDir(id: String) = File(sessionsRoot(), id)
    fun isSessionId(id: String) = sessionName.matches(id)

    fun sessionFile(id: String, name: String): File? {
        if (!isSessionId(id) || !resultFile.matches(name)) return null
        val f = File(sessionDir(id), name)
        return if (f.isFile) f else null
    }
    fun sessionMeta(id: String): JSONObject? {
        if (!isSessionId(id)) return null
        return try { JSONObject(File(sessionDir(id), "meta.json").readText()) } catch (_: Exception) { null }
    }
    fun sessionFiles(id: String): List<String> {
        if (!isSessionId(id)) return emptyList()
        return sessionDir(id).listFiles()?.filter { it.isFile && resultFile.matches(it.name) }?.map { it.name }?.sorted() ?: emptyList()
    }
    /** A session is servable when its metadata and the final photo exist (it is renamed into place only when complete). */
    fun hasSession(id: String) = sessionMeta(id) != null && sessionFile(id, "photo.jpg") != null

    fun localSessions(eventId: String): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        for (d in sessionsRoot().listFiles() ?: emptyArray()) {
            if (!d.isDirectory || !sessionName.matches(d.name)) continue
            val meta = sessionMeta(d.name) ?: continue
            if (meta.optString("eventId") != eventId) continue
            val s = JSONObject(meta.toString())
            s.put("id", d.name)
            s.put("created", meta.optLong("created", d.lastModified()))
            s.put("files", JSONArray(sessionFiles(d.name)))
            out.add(s)
        }
        return out.sortedByDescending { it.optLong("created") }
    }
    fun removeSession(id: String) { if (isSessionId(id)) sessionDir(id).deleteRecursively() }

    // ---- background outputs: the photo is servable at once; Live Photo and GIF are added afterwards.
    // sessions/<id>/processing.json: {"live":"pending|done|failed|none","gif":"pending|done|failed|none"}
    private val stateLock = Any()
    private fun stateFile(id: String) = File(sessionDir(id), "processing.json")

    fun outputStates(id: String): Map<String, String> {
        if (!isSessionId(id)) return emptyMap()
        return try {
            val o = JSONObject(stateFile(id).readText())
            val out = LinkedHashMap<String, String>()
            for (k in listOf("live", "gif")) out[k] = o.optString(k, "none")
            out
        } catch (_: Exception) { emptyMap() }
    }

    fun setOutputState(id: String, key: String, state: String) {
        if (!isSessionId(id) || !sessionDir(id).isDirectory) return
        synchronized(stateLock) {
            val o = try { JSONObject(stateFile(id).readText()) } catch (_: Exception) { JSONObject() }
            o.put(key, state)
            val tmp = File(sessionDir(id), "processing.json.tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(stateFile(id))) { stateFile(id).writeText(o.toString()); tmp.delete() }
        }
    }

    /** At start-up: anything still "pending" was interrupted (its source clips are gone), so mark it failed and drop partial files. */
    fun failStaleOutputs() {
        for (d in sessionsRoot().listFiles() ?: return) {
            if (!d.isDirectory || !sessionName.matches(d.name)) continue
            val st = outputStates(d.name)
            for ((k, v) in st) if (v == "pending") setOutputState(d.name, k, "failed")
            d.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
        }
    }

    fun retentionDays(id: String): Int {
        val eid = sessionMeta(id)?.optString("eventId") ?: ""
        val ev = if (eid.isNotEmpty()) event(eid) else null
        return (ev?.optInt("retention", 10) ?: 10).coerceAtLeast(1)
    }
    fun createdAt(id: String): Long = sessionMeta(id)?.optLong("created", 0L)?.takeIf { it > 0 } ?: sessionDir(id).lastModified()
    fun expiresAt(id: String): Long = createdAt(id) + retentionDays(id) * DAY_MS
    fun daysLeft(id: String): Int = Math.ceil((expiresAt(id) - now()) / DAY_MS.toDouble()).toInt()
    fun sessionStatus(id: String): String {
        val d = daysLeft(id)
        return when { d <= 0 -> "Expires today"; d == 1 -> "Link valid for 1 more day"; else -> "Link valid for $d more days" }
    }

    /** Deletes sessions past their event's retention. This is the only copy now, so it is the real deletion. */
    fun cleanup() {
        val root = sessionsRoot()
        val live = ArrayList<File>()
        for (d in root.listFiles() ?: return) {
            if (!d.isDirectory || !sessionName.matches(d.name)) continue   // ".<id>" temp dirs are being written
            if (now() > expiresAt(d.name)) d.deleteRecursively() else live.add(d)
        }
        if (root.usableSpace < MIN_FREE_BYTES) {
            for (d in live.sortedBy { createdAt(it.name) }) {
                if (root.usableSpace >= MIN_FREE_BYTES) break
                d.deleteRecursively()
            }
        }
    }

    // ---- printing: the desktop app is only a print endpoint ----
    fun printMax(id: String): Int {
        val eid = sessionMeta(id)?.optString("eventId") ?: ""
        val ev = if (eid.isNotEmpty()) event(eid) else null
        return (ev?.optInt("copies", 1) ?: 1).coerceAtLeast(0)
    }
    fun printerReady() = printerAddr().isNotBlank()
    private fun printStateFile(id: String) = File(sessionDir(id), "print.json")
    fun printUsed(id: String): Int = try { JSONObject(printStateFile(id).readText()).optInt("used", 0) } catch (_: Exception) { 0 }
    private fun setPrintUsed(id: String, n: Int) { try { printStateFile(id).writeText(JSONObject().put("used", n).toString()) } catch (_: Exception) { } }

    /**
     * Sends the framed photo to the print host. Returns (httpCode, copiesStillAllowed).
     * 200 printed, 409 limit reached, 404 session gone, anything else = the host refused it.
     * Throws [IOException] when the print host cannot be reached.
     */
    fun print(id: String, copies: Int): Pair<Int, Int> {
        synchronized(printLock) {
            val remaining = (printMax(id) - printUsed(id)).coerceAtLeast(0)
            if (copies > remaining) return 409 to remaining
            val f = sessionFile(id, "photo.jpg") ?: return 404 to remaining
            val code = postPrint(f, copies, id)
            if (code == 200) { setPrintUsed(id, printUsed(id) + copies); return 200 to (remaining - copies) }
            return code to remaining
        }
    }

    private fun postPrint(file: File, copies: Int, id: String): Int {
        val base = printerAddr()
        if (base.isBlank()) throw IOException("Print host is not set")
        val c = URL("$base/api/v1/print").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.connectTimeout = 4000; c.readTimeout = 60000; c.doOutput = true
            c.setRequestProperty("Content-Type", "image/jpeg")
            c.setRequestProperty("X-Copies", copies.toString())
            c.setRequestProperty("X-Session", id)
            val key = printerKey(); if (key.isNotBlank()) c.setRequestProperty("Authorization", "Bearer $key")
            c.setFixedLengthStreamingMode(file.length())
            file.inputStream().use { i -> c.outputStream.use { o -> i.copyTo(o) } }
            val code = c.responseCode
            (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() }
            return code
        } finally { c.disconnect() }
    }

    /** Quick reachability check for the Settings > Server page. */
    fun testPrinter(addr: String): String {
        if (addr.isBlank()) return "Print host is not set"
        return try {
            val c = URL("$addr/api/v1/health").openConnection() as HttpURLConnection
            try { c.connectTimeout = 2500; c.readTimeout = 2500; if (c.responseCode == 200) "Print host reachable" else "Print host answered ${c.responseCode}" } finally { c.disconnect() }
        } catch (e: Exception) { "Cannot reach the print host" }
    }
}
