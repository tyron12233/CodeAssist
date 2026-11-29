package dev.ide.adbcompanion

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import dev.ide.adb.AdbConnection
import dev.ide.adb.AdbKey
import dev.ide.adb.AdbPairing
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * This device's own Wireless debugging as an install route: pair once, then each Run is `adb install`ed over
 * loopback. An install that comes through adb is the one Android's developer verification leaves open to
 * developers, and it needs no confirmation prompt.
 *
 * State lives in the app's files: the client key (`adb/adbkey`, created only by [pair], so two processes never
 * mint different keys) and `adb/state.properties` (paired, last TLS port). CodeAssist calls in from several processes, so
 * everything here reads that state fresh rather than caching it.
 *
 * Wireless debugging advertises itself over mDNS; every phone on the Wi-Fi does, so a service only counts when
 * it resolves to one of this device's own addresses. The connection itself always goes to 127.0.0.1.
 */
internal object WirelessAdb {
    private const val PAIRING_SERVICE = "_adb-tls-pairing._tcp"
    private const val CONNECT_SERVICE = "_adb-tls-connect._tcp"
    private const val LOOPBACK = "127.0.0.1"
    private const val TAG = "WirelessAdb"

    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    private fun dir(context: Context) = File(context.filesDir, "adb")
    private fun keyFile(context: Context): Path = File(dir(context), "adbkey").toPath()
    private fun stateFile(context: Context) = File(dir(context), "state.properties")

    private fun keyName(): String = "CodeAssist@" + (Build.MODEL ?: "device").replace(' ', '_')

    fun isPaired(context: Context): Boolean =
        isSupported && keyFile(context).toFile().isFile && readState(context).getProperty("paired") == "true"

    /** Pairs with the "Pair device with pairing code" dialog open on this device. Throws with a reason. */
    fun pair(context: Context, code: String) {
        require(isSupported) { "Wireless debugging needs Android 11 or later" }
        val port = findOwnService(context, PAIRING_SERVICE, 8_000)
            ?: throw IOException("No pairing dialog found. Open Wireless debugging → Pair device with pairing code, then enter the code again.")
        val key = AdbKey.loadOrCreate(keyFile(context))
        AdbPairing.pair(LOOPBACK, port, code, key, keyName())
        writeState(context) { it["paired"] = "true" }
    }

    fun forget(context: Context) {
        keyFile(context).toFile().delete()
        stateFile(context).delete()
    }

    sealed interface Outcome {
        /** The package manager took it. */
        data object Installed : Outcome

        /** The package manager refused it ([message] is its `Failure [...]` line): the system installer would too. */
        data class Rejected(val message: String) : Outcome

        /** adb could not be reached or would not let us in; [reason] says why, and the caller installs another way. */
        data class Unavailable(val reason: String) : Outcome
    }

    /**
     * Installs [apk] over this device's Wireless debugging; [name] is the file name CodeAssist built it under,
     * for the log. CodeAssist calls this only for an APK its own build made.
     */
    fun install(context: Context, apk: Path, name: String, log: (String) -> Unit): Outcome {
        if (!isPaired(context)) return Outcome.Unavailable("not paired")
        val key = runCatching { AdbKey.fromPkcs8(keyFile(context).toFile().readBytes()) }
            .getOrElse { return Outcome.Unavailable("the pairing key could not be read") }
        val connection = when (val c = connect(context, key)) {
            is Connect.Up -> c.connection
            Connect.Refused -> return Outcome.Unavailable(
                "Wireless debugging no longer accepts this pairing (it expires after a week unused). Pair again in CodeAssist: Settings → Wireless debugging",
            )
            Connect.Off -> return Outcome.Unavailable(
                "Wireless debugging is off. Turn it on in Developer options to install without the system prompt",
            )
            Connect.NotFound -> return Outcome.Unavailable(
                "Wireless debugging did not say which port it is on. Turn it off and on again in Developer options",
            )
        }
        return connection.use { conn ->
            log("Installing $name over Wireless debugging…")
            val reply = try {
                conn.install(apk, listOf("-r", "-t", "-d", "--user", "current"))
            } catch (e: IOException) {
                return Outcome.Unavailable("the adb connection dropped (${e.message})")
            }
            classify(reply)
        }
    }

    /**
     * Stops the Run only for a refusal the system installer would hit too (wrong signature, a broken APK, no
     * space, a downgrade). Anything else, a phone maker's switch against adb installs above all (Xiaomi's
     * "Install via USB" answers INSTALL_FAILED_USER_RESTRICTED), falls back to the system installer.
     */
    private fun classify(reply: String): Outcome = when {
        reply.startsWith("Success") -> Outcome.Installed
        FINAL_FAILURES.any { it in reply } -> Outcome.Rejected(reply)
        "INSTALL_FAILED_USER_RESTRICTED" in reply -> Outcome.Unavailable(
            "This phone blocks installs over adb. Turn on Install via USB in Developer options to allow them",
        )
        else -> Outcome.Unavailable("the install over Wireless debugging was refused (${reply.ifBlank { "no reply" }})")
    }

    private val FINAL_FAILURES = listOf(
        "INSTALL_FAILED_UPDATE_INCOMPATIBLE", "INSTALL_FAILED_INVALID_APK", "INSTALL_PARSE_FAILED",
        "INSTALL_FAILED_INSUFFICIENT_STORAGE", "INSTALL_FAILED_VERSION_DOWNGRADE", "INSTALL_FAILED_OLDER_SDK",
        "INSTALL_FAILED_NO_MATCHING_ABIS", "INSTALL_FAILED_DUPLICATE_PERMISSION", "INSTALL_FAILED_CONFLICTING_PROVIDER",
    )

    /** Whether Wireless debugging is switched on, or null when this app may not read that setting. */
    internal fun wirelessDebuggingOn(context: Context): Boolean? = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled") == 1
    }.getOrNull()

    private sealed interface Connect {
        class Up(val connection: AdbConnection) : Connect
        /** adbd answered but refused our key: the pairing was revoked or expired. */
        data object Refused : Connect
        /** Nothing listening: Wireless debugging is off, or this phone is not on Wi-Fi. */
        data object Off : Connect
        /** Wireless debugging is on but did not say which port it is on. */
        data object NotFound : Connect
    }

    /**
     * A connection to this device's adbd: the last TLS port first (no discovery wait), then whatever the mDNS
     * advertisement says now (the port changes each time Wireless debugging is turned on). Wireless debugging
     * switches itself off on every Wi-Fi change and reboot, so that is checked first and costs a Run nothing.
     */
    private fun connect(context: Context, key: AdbKey): Connect {
        if (wirelessDebuggingOn(context) == false) return Connect.Off
        val cached = readState(context).getProperty("port")?.toIntOrNull()
        if (cached != null) tryConnect(cached, key).let { if (it !is Connect.Off) return it }
        // adbd announces the service when Wireless debugging starts and does not always answer a later query
        // from this same phone; when it is not found, turning Wireless debugging off and on announces it again.
        val port = findOwnService(context, CONNECT_SERVICE, 3_000) ?: return Connect.NotFound
        if (port == cached) return Connect.Off
        return tryConnect(port, key).also { if (it is Connect.Up) writeState(context) { s -> s["port"] = port.toString() } }
    }

    private fun tryConnect(port: Int, key: AdbKey, timeoutMs: Int = 5_000): Connect = try {
        Connect.Up(AdbConnection.connect(LOOPBACK, port, key, keyName(), timeoutMs = timeoutMs))
    } catch (e: AdbConnection.AdbException) {
        Connect.Refused
    } catch (e: IOException) {
        Connect.Off
    }

    /**
     * The port of an mDNS [type] service advertised by this device itself, or null after [timeoutMs]. NSD
     * resolves one service at a time, so found services are queued and resolved in turn.
     */
    private fun findOwnService(context: Context, type: String, timeoutMs: Long): Int? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        val own = ownAddresses()
        val found = LinkedBlockingQueue<NsdServiceInfo>()
        val result = AtomicInteger(-1)
        val done = CountDownLatch(1)
        val started = AtomicBoolean(false)
        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { started.set(true) }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                android.util.Log.w(TAG, "discovery of $type failed: $errorCode")
                done.countDown()
            }
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                android.util.Log.d(TAG, "found $type ${serviceInfo.serviceName}")
                found.offer(serviceInfo)
            }
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, discovery)
        val resolver = Thread {
            while (done.count > 0) {
                val info = found.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val resolved = CountDownLatch(1)
                @Suppress("DEPRECATION")
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        android.util.Log.d(TAG, "resolve of ${serviceInfo.serviceName} failed: $errorCode")
                        resolved.countDown()
                    }
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        @Suppress("DEPRECATION") val host = serviceInfo.host
                        android.util.Log.d(TAG, "resolved ${serviceInfo.serviceName} -> $host:${serviceInfo.port} (own: ${host in own})")
                        if (host != null && host in own) {
                            result.set(serviceInfo.port)
                            done.countDown()
                        }
                        resolved.countDown()
                    }
                })
                resolved.await(3, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true; name = "adb-mdns"; start() }
        done.await(timeoutMs, TimeUnit.MILLISECONDS)
        done.countDown()
        resolver.join(1_000)
        if (started.get()) runCatching { nsd.stopServiceDiscovery(discovery) }
        return result.get().takeIf { it > 0 }
    }

    private fun ownAddresses(): Set<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }.toSet()
    }.getOrDefault(emptySet())

    private fun readState(context: Context): Properties = Properties().apply {
        val f = stateFile(context)
        if (f.isFile) runCatching { f.inputStream().use { load(it) } }
    }

    @Synchronized
    private fun writeState(context: Context, edit: (Properties) -> Unit) {
        val props = readState(context)
        edit(props)
        dir(context).mkdirs()
        val tmp = File(dir(context), "state.properties.tmp")
        tmp.outputStream().use { props.store(it, null) }
        tmp.renameTo(stateFile(context))
    }
}
