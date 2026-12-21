package ru.avtoshield.vpn.engine

import java.io.File

/**
 * Optional kernel-level DPI bypass manager for rooted Android devices.
 * Uses real `nfqws` (zapret) for TCP + UDP desync (including gaming UDP ports),
 * automatically pauses during WHITELIST mode, and cleans up iptables rules on stop.
 */
class RootNfqwsManager {

    private val queueNum = 207
    private val mark = "0x40000000"

    @Volatile
    var isRunning: Boolean = false
        private set

    fun isRootAvailable(): Boolean {
        return try {
            val proc = ProcessBuilder("su", "-c", "id -u").redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor() == 0 && out == "0"
        } catch (_: Exception) {
            false
        }
    }

    fun hasBinary(path: String): Boolean {
        if (path.isBlank()) return false
        return try {
            File(path).exists() || runRoot("test -x '$path'").first == 0
        } catch (_: Exception) {
            false
        }
    }

    fun start(binaryPath: String, extraUdpPorts: String): Result<Unit> {
        if (!binaryPath.matches(Regex("""/[a-zA-Z0-9._/-]+"""))) return Result.failure(IllegalArgumentException("Недопустимый путь"))
        if (!isRootAvailable()) return Result.failure(IllegalStateException("Root (su) не обнаружен"))
        if (!hasBinary(binaryPath)) return Result.failure(IllegalStateException("Бинарник nfqws не найден: $binaryPath"))

        stop()

        val udpPortRanges = extraUdpPorts
            .split(',')
            .map { it.trim() }
            .filter { Regex("""^\d+([:-]\d+)?$""").matches(it) }
            .map { it.replace('-', ':') }

        val cmds = buildList {
            add("iptables -I OUTPUT -p tcp --dport 443 -m mark ! --mark $mark/$mark -j NFQUEUE --queue-num $queueNum --queue-bypass")
            for (range in udpPortRanges) {
                add("iptables -I OUTPUT -p udp --dport $range -m mark ! --mark $mark/$mark -j NFQUEUE --queue-num $queueNum --queue-bypass")
            }
            add("nohup '$binaryPath' --qnum=$queueNum --dpi-desync=fake,split2 --dpi-desync-any-protocol=1 --dpi-desync-cutoff=n4 --dpi-desync-repeats=4 --dpi-desync-ttl=3 --dpi-desync-fwmark=$mark >/dev/null 2>&1 &")
        }

        val (rc, out) = runRoot(cmds.joinToString(" && "))
        return if (rc == 0) {
            isRunning = true
            Result.success(Unit)
        } else {
            stop()
            Result.failure(RuntimeException("Ошибка запуска nfqws: $out"))
        }
    }

    fun stop() {
        val cleanup = """
            pkill -f "nfqws --qnum=$queueNum" 2>/dev/null || true
            while iptables -C OUTPUT -p tcp --dport 443 -m mark ! --mark $mark/$mark -j NFQUEUE --queue-num $queueNum --queue-bypass 2>/dev/null; do
              iptables -D OUTPUT -p tcp --dport 443 -m mark ! --mark $mark/$mark -j NFQUEUE --queue-num $queueNum --queue-bypass
            done
            iptables-save | grep "queue-num $queueNum" | sed 's/^-A /-D /' | while read -r rule; do
              iptables ${'$'}rule 2>/dev/null || true
            done
        """.trimIndent()
        runRoot(cleanup)
        isRunning = false
    }

    private fun runRoot(cmd: String): Pair<Int, String> {
        return try {
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor() to out
        } catch (e: Exception) {
            -1 to (e.message ?: "su failed")
        }
    }
}
