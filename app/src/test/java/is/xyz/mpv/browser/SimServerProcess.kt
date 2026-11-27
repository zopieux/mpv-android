package `is`.xyz.mpv.browser

import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

class SimServerProcess private constructor(
    private val process: Process,
    val rootDir: File,
    val readyFile: File,
    val values: Map<String, String>,
) : Closeable {

    fun prop(key: String): String = values[key] ?: error("Missing '$key' in sim ready payload: $values")

    fun intProp(key: String): Int = prop(key).toInt()

    override fun close() {
        process.destroy()
        if (!process.waitFor(3, TimeUnit.SECONDS)) {
            process.destroyForcibly()
        }
        runCatching { readyFile.delete() }
    }

    companion object {
        fun start(
            mode: String,
            rootDir: File,
            extraArgs: List<String> = emptyList(),
        ): SimServerProcess {
            val script = resolveScript()
            val readyFile = File(rootDir.parentFile ?: rootDir, "sim-ready-${UUID.randomUUID()}.json")
            val cmd = mutableListOf(
                "python3",
                script.absolutePath,
                "--mode", mode,
                "--bind-ip", "127.0.0.1",
                "--root-dir", rootDir.absolutePath,
                "--ready-file", readyFile.absolutePath,
            )
            cmd.addAll(extraArgs)

            val proc = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()

            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) {
                    val output = proc.inputStream.bufferedReader().readText()
                    error("sim_servers.py exited prematurely (${proc.exitValue()}): $output")
                }
                if (readyFile.isFile && readyFile.length() > 2L) {
                    val raw = readyFile.readText()
                    if (raw.trimEnd().endsWith("}")) {
                        return SimServerProcess(proc, rootDir, readyFile, parseSimpleJson(raw))
                    }
                }
                Thread.sleep(50)
            }
            proc.destroyForcibly()
            val out = runCatching { proc.inputStream.bufferedReader().readText() }.getOrDefault("")
            error("Timed out waiting for sim_servers.py ready file. Output: $out")
        }

        private fun resolveScript(): File {
            val candidates = listOf(
                File("tools/sim_servers.py"),
                File("../tools/sim_servers.py"),
            )
            return candidates.firstOrNull { it.isFile }
                ?: error("Could not find tools/sim_servers.py from ${File(".").absolutePath}")
        }

        // Minimal recursive flattener for sim_servers.py's JSON payload so JVM tests need no org.json.
        internal fun parseSimpleJson(raw: String): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            val s = raw.trim()
            var idx = 0

            fun skipWs() {
                while (idx < s.length && s[idx].isWhitespace()) idx++
            }

            fun readString(): String {
                require(s[idx] == '"') { "Expected string at $idx in $s" }
                idx++
                val sb = StringBuilder()
                while (idx < s.length) {
                    val ch = s[idx++]
                    if (ch == '"') return sb.toString()
                    if (ch == '\\' && idx < s.length) {
                        val esc = s[idx++]
                        sb.append(
                            when (esc) {
                                '"' -> '"'
                                '\\' -> '\\'
                                '/' -> '/'
                                'n' -> '\n'
                                'r' -> '\r'
                                't' -> '\t'
                                else -> esc
                            },
                        )
                    } else {
                        sb.append(ch)
                    }
                }
                error("Unterminated string")
            }

            fun readValue(prefix: String) {
                skipWs()
                when (s[idx]) {
                    '{' -> {
                        idx++
                        skipWs()
                        if (s[idx] == '}') {
                            idx++
                            return
                        }
                        while (true) {
                            skipWs()
                            val key = readString()
                            skipWs()
                            require(s[idx++] == ':')
                            val fullKey = if (prefix.isEmpty()) key else "$prefix.$key"
                            readValue(fullKey)
                            skipWs()
                            if (s[idx] == ',') {
                                idx++
                            } else if (s[idx] == '}') {
                                idx++
                                break
                            } else {
                                error("Unexpected char '${s[idx]}' at $idx")
                            }
                        }
                    }
                    '"' -> result[prefix] = readString()
                    else -> {
                        val start = idx
                        while (idx < s.length && s[idx] !in charArrayOf(',', '}', ' ', '\n', '\r', '\t')) idx++
                        result[prefix] = s.substring(start, idx)
                    }
                }
            }

            readValue("")
            return result
        }
    }
}
