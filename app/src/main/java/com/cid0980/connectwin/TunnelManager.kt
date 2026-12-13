package com.cid0980.connectwin

import android.content.Context
import android.net.ConnectivityManager
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate

class TunnelManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onUrlChanged: (String?) -> Unit
) {
    private var loopJob: Job? = null
    @Volatile
    private var currentProcess: Process? = null

    private val quickUrlRegex = Regex("https://[a-z0-9-]+\\.trycloudflare\\.com")
    private val edgeProtoRegex = Regex("protocol=([a-z0-9]+)")

    /**
     * In "auto" mode cloudflared tries QUIC (UDP 7844) and drops to HTTP/2 itself.
     * Some networks still leave it stuck, so after [AUTO_FALLBACK_AFTER] runs in a row
     * that never registered an edge connection we pin HTTP/2 for the rest of this
     * session. An explicit "quic" or "http2" choice is never overridden.
     */
    @Volatile
    private var sessionForceHttp2 = false
    private var runsWithoutEdge = 0

    fun start() {
        stop()
        BridgeState.update { it.copy(tunnelStatus = "Starting...", tunnelUrl = null) }
        onUrlChanged(null)
        sessionForceHttp2 = false
        runsWithoutEdge = 0
        loopJob = scope.launch(Dispatchers.IO) {
            val caBundle = ensureCaBundle()
            while (isActive) {
                try {
                    runOnce(caBundle)
                } catch (t: Throwable) {
                    if (!isActive) return@launch
                    BridgeState.update {
                        it.copy(tunnelStatus = "Reconnecting...", tunnelUrl = null, lastError = t.message?.take(120))
                    }
                    BridgeState.log("Tunnel error: ${t.message}")
                }
                if (isActive) {
                    BridgeState.update { it.copy(tunnelStatus = "Reconnecting...", tunnelUrl = null) }
                    onUrlChanged(null)
                    delay(3500L)
                }
            }
        }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
        runCatching { currentProcess?.destroyForcibly() }
        currentProcess = null
        onUrlChanged(null)
    }

    private fun resolveBinary(): File {
        val libDir = File(context.applicationInfo.nativeLibraryDir)
        val f = File(libDir, "libcloudflared.so")
        if (!f.exists()) {
            throw IllegalStateException("libcloudflared.so missing in ${libDir.absolutePath}")
        }
        return f
    }

    /**
     * Exports Android's trusted system CA certificates into a PEM bundle so
     * statically compiled Go `cloudflared` (SSL_CERT_FILE) verifies TLS cleanly
     * across Android 11–16 (including APEX conscrypt cert stores).
     */
    private fun ensureCaBundle(): File {
        val out = File(context.filesDir, "cacert.pem")
        if (out.exists() && out.length() > 10_000L) return out
        val sb = StringBuilder()
        val ks = KeyStore.getInstance("AndroidCAStore")
        ks.load(null, null)
        val aliases = ks.aliases()
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            val cert = ks.getCertificate(alias) as? X509Certificate ?: continue
            val b64 = Base64.encodeToString(cert.encoded, Base64.NO_WRAP)
            sb.append("-----BEGIN CERTIFICATE-----\n")
            b64.chunked(64).forEach { line ->
                sb.append(line).append('\n')
            }
            sb.append("-----END CERTIFICATE-----\n")
        }
        out.writeText(sb.toString())
        return out
    }

    private fun activeDnsServers(): String {
        val list = mutableListOf<String>()
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val lp = cm.getLinkProperties(cm.activeNetwork)
            lp?.dnsServers?.forEach { addr ->
                val host = addr.hostAddress ?: return@forEach
                // Prefer IPv4 DNS or bracketed IPv6
                if (!host.contains(":")) {
                    list.add("$host:53")
                }
            }
        }
        list.addAll(listOf("1.1.1.1:53", "8.8.8.8:53", "9.9.9.9:53"))
        return list.distinct().joinToString(",")
    }

    private fun runOnce(caBundle: File) {
        val bin = resolveBinary()
        val namedToken = BridgeState.getNamedTunnelToken(context)
        val customHost = BridgeState.getCustomHostname(context)
        val chosen = BridgeState.getTunnelProtocol(context)
        val proto = if (chosen == "auto" && sessionForceHttp2) "http2" else chosen
        val edgeRegistered = java.util.concurrent.atomic.AtomicBoolean(false)

        val args = mutableListOf(
            bin.absolutePath,
            "tunnel",
            "--no-autoupdate",
            "--protocol", proto,
            "--edge-ip-version", "4"
        )

        if (namedToken.isNotBlank()) {
            args.addAll(listOf("run", "--token", namedToken))
            BridgeState.update {
                it.copy(
                    tunnelStatus = "Connecting (Named Tunnel)...",
                    tunnelUrl = customHost.ifBlank { "(Named Tunnel active — check CF Dashboard)" }
                )
            }
            if (customHost.isNotBlank()) onUrlChanged(customHost)
        } else {
            args.addAll(listOf("--url", "http://127.0.0.1:${BridgeState.HTTP_PORT}"))
            BridgeState.update { it.copy(tunnelStatus = "Requesting Quick Tunnel...", tunnelUrl = null) }
        }

        val pb = ProcessBuilder(args)
            .directory(context.filesDir)
            .redirectErrorStream(true)

        pb.environment().apply {
            put("HOME", context.filesDir.absolutePath)
            put("SSL_CERT_FILE", caBundle.absolutePath)
            put("CONNECTWIN_DNS", activeDnsServers())
            put("TUNNEL_METRICS", "127.0.0.1:0")
        }

        val proc = pb.start()
        currentProcess = proc
        BridgeState.log("cloudflared started (pid-alive=${proc.isAlive}, proto=$proto${if (proto != chosen) " [fallback from $chosen]" else ""})")

        // cloudflared retries forever on its own, so a run that never reaches the edge
        // would never exit. On auto, stop it after a grace period so the fallback can act.
        val edgeWatch = if (chosen == "auto" && !sessionForceHttp2) {
            scope.launch(Dispatchers.IO) {
                delay(EDGE_GRACE_MS)
                if (!edgeRegistered.get() && proc.isAlive) {
                    BridgeState.log("No edge connection after ${EDGE_GRACE_MS / 1000}s on auto; restarting cloudflared")
                    runCatching { proc.destroy() }
                }
            }
        } else null

        var quickUrl: String? = null
        proc.inputStream.bufferedReader().useLines { lines ->
            for (line in lines) {
                if (currentProcess !== proc) break
                if (line.contains("Registered tunnel connection")) {
                    if (!edgeRegistered.get()) {
                        val used = edgeProtoRegex.find(line)?.groupValues?.get(1) ?: "?"
                        BridgeState.log("Edge connection up (protocol=$used)")
                    }
                    edgeRegistered.set(true)
                    runsWithoutEdge = 0
                }
                if (namedToken.isBlank()) quickUrlRegex.find(line)?.let { quickUrl = it.value }
                val url = quickUrl
                if (url != null && edgeRegistered.get() && BridgeState.snapshot.value.tunnelUrl != url) {
                    BridgeState.update {
                        it.copy(tunnelStatus = "Connected", tunnelUrl = url, lastError = null)
                    }
                    BridgeState.log("Tunnel LIVE -> $url")
                    onUrlChanged(url)
                } else if (namedToken.isNotBlank() && line.contains("Registered tunnel connection")) {
                    BridgeState.update {
                        it.copy(
                            tunnelStatus = "Connected (Named)",
                            lastError = null
                        )
                    }
                    onUrlChanged(customHost)
                    BridgeState.log("Named tunnel registered")
                } else if (line.contains("ERR ") || line.contains("error=")) {
                    BridgeState.log("cf: ${line.take(140)}")
                }
            }
        }

        val rc = proc.waitFor()
        edgeWatch?.cancel()
        BridgeState.log("cloudflared exited (rc=$rc)")
        if (!edgeRegistered.get() && chosen == "auto" && !sessionForceHttp2) {
            runsWithoutEdge++
            if (runsWithoutEdge >= AUTO_FALLBACK_AFTER) {
                sessionForceHttp2 = true
                BridgeState.log("No edge connection in $runsWithoutEdge tries on auto; using http2 until the tunnel is restarted")
            }
        }
    }

    private companion object {
        const val AUTO_FALLBACK_AFTER = 2
        const val EDGE_GRACE_MS = 30_000L
    }
}
