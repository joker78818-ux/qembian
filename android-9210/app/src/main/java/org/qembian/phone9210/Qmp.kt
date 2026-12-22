package org.qembian.phone9210

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/** The thinnest QMP client: one connection to QEMU's unix socket (-qmp unix:...) for the screendump
 *  the screen poll uses (the desktop window does the same, eka1/tools/ngage_phone.py). QMP is
 *  newline-delimited JSON; asynchronous events can arrive between a command and its answer and are
 *  skipped. Used from the poll thread only. */
class QmpSocket(private val path: String) {
    private var socket: LocalSocket? = null
    private var reader: BufferedReader? = null
    private var writer: OutputStreamWriter? = null

    fun connect(): Boolean {
        return try {
            val s = LocalSocket()
            s.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
            socket = s
            reader = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8))
            writer = OutputStreamWriter(s.outputStream, Charsets.UTF_8)
            readMessage()                       // QEMU's greeting
            execute("qmp_capabilities")
        } catch (e: Exception) {
            close()
            false
        }
    }

    /** QMP's screendump command: QEMU writes the board's console (the 9210's 640x200 screen) as a
     *  PPM to [filename] and answers when it is done. */
    fun screendump(filename: String): Boolean {
        val esc = filename.replace("\\", "\\\\").replace("\"", "\\\"")
        return execute("screendump", "\"filename\":\"$esc\"")
    }

    fun quit() {
        execute("quit")
        close()
    }

    fun close() {
        try {
            socket?.close()
        } catch (e: Exception) {
            // already gone
        }
        socket = null
        reader = null
        writer = null
    }

    private fun execute(command: String, args: String = ""): Boolean {
        val w = writer ?: return false
        val body = if (args.isEmpty()) "{}" else "{$args}"
        return try {
            w.write("{\"execute\":\"$command\",\"arguments\":$body}\n")
            w.flush()
            while (true) {
                val line = readMessage() ?: return false
                if (line.contains("\"event\"")) continue
                return line.contains("\"return\"")
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun readMessage(): String? {
        val r = reader ?: return null
        return try {
            r.readLine()
        } catch (e: Exception) {
            null
        }
    }
}
