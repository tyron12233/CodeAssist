package dev.ide.android.spike

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/** The program the spike debugs: runs in the forked VM, off the test APK. */
object JdwpTarget {
    @JvmStatic
    fun main(args: Array<String>) {
        var total = 0
        for (i in 1..3) total += i * i
        println("done $total")
    }
}

/**
 * Whether the app can debug a program it runs in a forked `dalvikvm` over JDWP, from its own process (the
 * `untrusted_app` domain, which `run-as` does not reproduce). Forks the VM with ART's JVMTI plugin and libjdwp
 * as an agent listening on loopback, suspended at start; connects, does the JDWP handshake, asks the VM's
 * version, resumes it, and checks the program runs to its end.
 */
@RunWith(AndroidJUnit4::class)
class JdwpForkArtSpike {

    @Test
    fun appDebugsAForkedVmOverJdwp() {
        val launcher = "/apex/com.android.art/bin/dalvikvm64"
        val lib = "/apex/com.android.art/lib64"
        assumeTrue(File(launcher).exists() && File("$lib/libjdwp.so").exists())
        val testApk = InstrumentationRegistry.getInstrumentation().context.applicationInfo.sourceDir
        // The app APK carries the Kotlin stdlib the target needs.
        val appApk = InstrumentationRegistry.getInstrumentation().targetContext.applicationInfo.sourceDir
        val port = ServerSocket(0).use { it.localPort }
        val proc = ProcessBuilder(
            launcher,
            "-Xplugin:$lib/libopenjdkjvmti.so",
            "-agentpath:$lib/libjdwp.so=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:$port",
            "-cp", "$testApk:$appApk", JdwpTarget::class.java.name,
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader()
        try {
            val listening = out.readLine().orEmpty()
            Log.i(TAG, "fork: $listening (selinux ${File("/proc/self/attr/current").readText().trim()})")
            assertTrue("agent did not listen: $listening", "Listening for transport dt_socket" in listening)

            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 15_000
                val o = DataOutputStream(socket.getOutputStream())
                val i = DataInputStream(socket.getInputStream())
                o.write(HANDSHAKE.toByteArray()); o.flush()
                val reply = ByteArray(HANDSHAKE.length).also { i.readFully(it) }
                assertEquals(HANDSHAKE, String(reply))

                // VirtualMachine.Version (1, 1): description string, jdwp major/minor, vm version, vm name.
                command(o, id = 1, set = 1, cmd = 1)
                val version = readReply(i, expectId = 1)
                val description = DataInputStream(version.inputStream()).let { d ->
                    ByteArray(d.readInt()).also { d.readFully(it) }.toString(Charsets.UTF_8)
                }
                Log.i(TAG, "vm: $description")
                assertTrue(description.isNotBlank())

                // VirtualMachine.Resume (1, 9).
                command(o, id = 2, set = 1, cmd = 9)
                readReply(i, expectId = 2)
            }
            val rest = out.readText()
            Log.i(TAG, "program: $rest")
            assertTrue(proc.waitFor(30, TimeUnit.SECONDS))
            assertTrue("program output: $rest", "done 14" in rest)
        } finally {
            proc.destroy()
        }
    }

    private fun command(o: DataOutputStream, id: Int, set: Int, cmd: Int, data: ByteArray = ByteArray(0)) {
        o.writeInt(11 + data.size); o.writeInt(id); o.writeByte(0); o.writeByte(set); o.writeByte(cmd); o.write(data)
        o.flush()
    }

    /** Reads packets until the reply to [expectId], skipping events; returns its data. */
    private fun readReply(i: DataInputStream, expectId: Int): ByteArray {
        while (true) {
            val length = i.readInt()
            val id = i.readInt()
            val flags = i.readByte().toInt()
            val errorOrCmd = i.readShort().toInt()
            val data = ByteArray(length - 11).also { i.readFully(it) }
            if (flags and 0x80 != 0 && id == expectId) {
                assertEquals("JDWP error for packet $id", 0, errorOrCmd)
                return data
            }
        }
    }

    private companion object {
        const val TAG = "JdwpForkArtSpike"
        const val HANDSHAKE = "JDWP-Handshake"
    }
}
