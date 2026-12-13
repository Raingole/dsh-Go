package io.github.ccch1mneyyy.dsh_app.phone.shell

import android.content.Context
import io.github.ccch1mneyyy.dsh_app.phone.background.Bundles
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** Only an explicit settings action may start su. Commands use the existing framed channel. */
internal class ShellRootBackend(private val context: Context) {
    private val channel = AtomicReference<ShellLink?>()

    fun current(): ShellConnection {
        val link = channel.get()
        return if (link != null && link.uid == 0 && link.alive()) ShellConnection(link)
        else ShellConnection(errorCode = "rootConnectRequired")
    }

    fun disconnect() { channel.getAndSet(null)?.close() }

    fun connect(wanted: () -> Boolean): ShellConnection {
        disconnect()
        if (!wanted()) return ShellConnection(errorCode = "cancelled")
        val info = context.applicationInfo
        val path = (listOf(info.sourceDir) + info.splitSourceDirs.orEmpty()).joinToString(":")
        val quoted = "'" + path.replace("'", "'\\''") + "'"
        val launch = "CLASSPATH=$quoted exec /system/bin/app_process /system/bin " +
            AndroidShellMain::class.java.name
        val process = try {
            ProcessBuilder("su", "-c", launch).redirectError(File("/dev/null")).start()
        } catch (_: IOException) {
            return ShellConnection(errorCode = "rootUnavailable")
        } catch (_: SecurityException) {
            return ShellConnection(errorCode = "rootUnavailable")
        }
        val input = process.inputStream
        val output = process.outputStream
        var synced = false
        val link = ShellLink("root", { request ->
            if (!synced) { ShellWire.sync(input); synced = true }
            ShellWire.write(output, Bundles.marshal(request))
            Bundles.unmarshal(ShellWire.read(input) ?: throw IOException("transportLost"))
        }, { process.isAlive }, {
            runCatching { output.close() }
            runCatching { input.close() }
            if (process.isAlive) process.destroy()
        })
        channel.set(link)
        var ready = false
        try {
            if (!wanted()) return ShellConnection(errorCode = "cancelled")
            // The device's Root manager may require an interactive grant on first connection.
            if (!link.probe(30_000L)) return ShellConnection(errorCode = "identityChanged")
            if (!wanted() || channel.get() !== link) return ShellConnection(errorCode = "cancelled")
            ready = true
            return ShellConnection(link)
        } catch (_: IOException) {
            return ShellConnection(errorCode = if (wanted()) "rootConnectFailed" else "cancelled")
        } finally {
            if (!ready) { channel.compareAndSet(link, null); link.close() }
        }
    }
}
