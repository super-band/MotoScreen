package com.jiche.carwith.screen

import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections

/**
 * Picks the fastest public GitHub download mirror for an APK.
 *
 * The probe downloads only the first 256 KiB from each mirror in parallel, so
 * the result reflects actual throughput on the current network rather than
 * just DNS latency. If every mirror fails, gh-proxy.com remains the fallback.
 */
internal object GithubProxy {
    private data class Probe(
        val label: String,
        val url: String,
        val bytes: Long,
        val elapsedMs: Long,
    ) {
        val kbps: Long get() = if (elapsedMs <= 0) 0 else bytes * 1000 / elapsedMs / 1024
    }

    private data class Mirror(val label: String, val prefix: String)

    private val mirrors = listOf(
        Mirror("gh-proxy.com", "https://gh-proxy.com/"),
        Mirror("gh-proxy.org", "https://gh-proxy.org/"),
        Mirror("ghfast.top", "https://ghfast.top/"),
        Mirror("ghproxy.net", "https://ghproxy.net/"),
    )

    fun fastestUrl(directUrl: String): String {
        if (!directUrl.startsWith("https://github.com/")) return directUrl

        val results = Collections.synchronizedList(ArrayList<Probe>())
        val workers = mirrors.map { mirror ->
            Thread({
                probe(mirror, directUrl)?.let(results::add)
            }, "gh-proxy-speed-${mirror.label}").apply {
                isDaemon = true
                start()
            }
        }
        workers.forEach { worker ->
            runCatching { worker.join(PROBE_TOTAL_TIMEOUT_MS) }
        }

        val ranked = synchronized(results) { results.sortedByDescending(Probe::kbps) }
        if (ranked.isEmpty()) {
            MiniState.log("[UPDATE] proxy speed: all mirrors failed; fallback gh-proxy.com")
            return mirrors.first().prefix + directUrl
        }
        MiniState.log(
            "[UPDATE] proxy speed: " +
                ranked.joinToString { "${it.label}=${it.kbps}KB/s" } +
                " → ${ranked.first().label}",
        )
        return ranked.first().url
    }

    private fun probe(mirror: Mirror, directUrl: String): Probe? {
        val connection = try {
            URL(mirror.prefix + directUrl).openConnection() as HttpURLConnection
        } catch (_: Exception) {
            return null
        }
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 4_000
            connection.readTimeout = 6_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Range", "bytes=0-262143")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", "MotoScreen update probe")
            connection.connect()
            val code = connection.responseCode
            if (code !in 200..299) return null

            val started = System.nanoTime()
            var total = 0L
            val buffer = ByteArray(16 * 1024)
            connection.inputStream.use { input ->
                while (total < PROBE_BYTES) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), PROBE_BYTES - total).toInt())
                    if (read <= 0) break
                    total += read
                    if ((System.nanoTime() - started) / 1_000_000 >= 5_000) break
                }
            }
            val elapsedMs = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1)
            if (total < MIN_VALID_BYTES) null else Probe(mirror.label, mirror.prefix + directUrl, total, elapsedMs)
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private const val PROBE_BYTES = 256 * 1024L
    private const val MIN_VALID_BYTES = 32 * 1024L
    private const val PROBE_TOTAL_TIMEOUT_MS = 7_000L
}
