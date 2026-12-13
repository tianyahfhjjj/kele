package com.tian.kele

import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * One-tap latency test.
 *
 * This measures plain TCP connect latency to each node's server:port (the
 * time to complete the TCP handshake, best of [ATTEMPTS] tries). It does not
 * run the proxy protocol, so it is a reachability/latency ranking, not a
 * throughput test; the UI labels it as TCP 延迟 accordingly.
 */
object SpeedTest {

    private const val ATTEMPTS = 2
    private const val TIMEOUT_MS = 3000

    /** Returns node id -> latency ms, or -1 when unreachable. Blocking call. */
    fun measureAll(nodes: List<Node>): Map<String, Long> {
        if (nodes.isEmpty()) return emptyMap()
        val pool = Executors.newFixedThreadPool(minOf(16, nodes.size))
        try {
            val futures = nodes.map { node ->
                node.id to pool.submit(Callable { measure(node) })
            }
            val results = LinkedHashMap<String, Long>()
            for ((id, future) in futures) {
                results[id] = try {
                    future.get((TIMEOUT_MS * ATTEMPTS + 2000).toLong(), TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    -1L
                }
            }
            return results
        } finally {
            pool.shutdownNow()
        }
    }

    private fun measure(node: Node): Long {
        var best = Long.MAX_VALUE
        repeat(ATTEMPTS) {
            val start = System.nanoTime()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(node.server, node.port), TIMEOUT_MS)
                }
                val elapsed = (System.nanoTime() - start) / 1_000_000
                if (elapsed < best) best = elapsed
            } catch (e: Exception) {
                // Unreachable attempt; keep trying / report -1 at the end.
            }
        }
        return if (best == Long.MAX_VALUE) -1L else best
    }
}
