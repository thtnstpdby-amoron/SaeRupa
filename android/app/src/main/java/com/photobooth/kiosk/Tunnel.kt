package com.photobooth.kiosk

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL

/**
 * Runs the cloudflared binary (shipped as jniLibs/arm64-v8a/libcloudflared.so, which Android lets us execute)
 * with the tunnel token, and restarts it when it exits. The tunnel's public hostname must point at
 * http://127.0.0.1:<server port> in the Cloudflare dashboard (an IP, so cloudflared needs no DNS to reach us).
 *
 * Android has no /etc/resolv.conf, so cloudflared's own (pure Go) resolver tries [::1]:53 and fails. It can look up
 * the SRV record through its built-in DNS-over-TLS fallback, but then cannot turn region1/region2.v2.argotunnel.com
 * into IP addresses. We resolve those two names here with Android's resolver and pass the addresses with --edge,
 * which makes cloudflared skip edge discovery entirely.
 */
object Tunnel {
    private const val METRICS_PORT = 20241
    private const val EDGE_PORT = 7844
    private val EDGE_HOSTS = listOf("region1.v2.argotunnel.com", "region2.v2.argotunnel.com")

    @Volatile var online = false
        private set
    @Volatile var state = "Not started"
        private set

    private val tail = ArrayDeque<String>()
    @Volatile private var generation = 0
    @Volatile private var running = false
    @Volatile private var process: Process? = null

    fun binary(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libcloudflared.so")
    fun logTail(): String = synchronized(tail) { tail.joinToString("\n") }

    @Synchronized fun start(ctx: Context) {
        if (running) return
        running = true
        generation++
        val g = generation
        val app = ctx.applicationContext
        Thread({ supervise(app, g) }, "tunnel").apply { isDaemon = true; start() }
    }

    @Synchronized fun stop() {
        generation++
        running = false
        process?.destroy(); process = null
        online = false; state = "Stopped"
    }

    fun restart(ctx: Context) { stop(); start(ctx) }

    private fun setState(g: Int, isOnline: Boolean, text: String) { if (g == generation) { online = isOnline; state = text } }
    private fun addLog(line: String) { synchronized(tail) { tail.addLast(line.take(300)); while (tail.size > 25) tail.removeFirst() } }
    private fun pause(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) { } }

    private fun supervise(ctx: Context, g: Int) {
        var backoff = 3000L
        while (g == generation) {
            val token = Net.tunnelToken()
            val bin = binary(ctx)
            if (token.isBlank()) { setState(g, false, "Not configured"); pause(5000); continue }
            if (!bin.isFile) { setState(g, false, "cloudflared binary missing"); pause(10000); continue }
            if (!bin.canExecute()) { setState(g, false, "cloudflared cannot be executed"); pause(10000); continue }

            setState(g, false, "Resolving Cloudflare")
            val edges = resolveEdges()
            if (edges.isEmpty()) {
                addLog("Cannot resolve Cloudflare's tunnel servers. Check that the tablet has internet access.")
                setState(g, false, "No internet or DNS")
                pause(5000); continue
            }
            addLog("Cloudflare edge: ${edges.joinToString(" ")}")
            setState(g, false, "Starting")
            val started = System.currentTimeMillis()
            try {
                val cmd = ArrayList<String>()
                cmd.addAll(listOf(bin.absolutePath, "tunnel", "--no-autoupdate", "--metrics", "127.0.0.1:$METRICS_PORT"))
                for (e in edges) { cmd.add("--edge"); cmd.add(e) }
                cmd.addAll(listOf("--edge-ip-version", "4", "run"))
                val pb = ProcessBuilder(cmd).redirectErrorStream(true)
                pb.environment().apply {
                    put("TUNNEL_TOKEN", token)               // env, not argv: keeps the token out of the process list
                    put("HOME", ctx.filesDir.absolutePath)
                    put("TMPDIR", ctx.cacheDir.absolutePath)
                    put("SSL_CERT_DIR", "/system/etc/security/cacerts")
                }
                val proc = pb.start()
                synchronized(this) { if (g != generation) { proc.destroy(); return }; process = proc }
                Thread({ readLog(proc) }, "tunnel-log").apply { isDaemon = true; start() }
                while (g == generation && proc.isAlive) {
                    val ready = isReady()
                    setState(g, ready, if (ready) "Online" else "Connecting")
                    pause(2000)
                }
                proc.destroy()
            } catch (e: Exception) {
                addLog("Could not start cloudflared: ${e.message}")
            }
            if (g != generation) return
            setState(g, false, "Stopped, restarting")
            backoff = if (System.currentTimeMillis() - started > 60_000) 3000L else (backoff * 2).coerceAtMost(60_000L)
            pause(backoff)
        }
    }

    /** Resolves both Cloudflare tunnel regions with Android's resolver; region addresses are interleaved so both are used. */
    private fun resolveEdges(): List<String> {
        val perHost = EDGE_HOSTS.map { host ->
            try { InetAddress.getAllByName(host).filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }.distinct() }
            catch (_: Exception) { emptyList() }
        }
        val out = ArrayList<String>()
        var i = 0
        while (perHost.any { i < it.size } && out.size < 8) { for (l in perHost) if (i < l.size) out.add("${l[i]}:$EDGE_PORT"); i++ }
        return out
    }

    private fun readLog(proc: Process) {
        try { proc.inputStream.bufferedReader().forEachLine { addLog(it) } } catch (_: Exception) { }
    }

    /** cloudflared answers 200 on /ready once at least one connection to Cloudflare's edge is registered. */
    private fun isReady(): Boolean = try {
        val c = URL("http://127.0.0.1:$METRICS_PORT/ready").openConnection() as HttpURLConnection
        try { c.connectTimeout = 1200; c.readTimeout = 1200; c.responseCode == 200 } finally { c.disconnect() }
    } catch (_: Exception) { false }
}
