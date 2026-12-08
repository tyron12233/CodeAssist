package dev.ide.vcs.impl

import dev.ide.vcs.VcsAuthException
import dev.ide.vcs.VcsCredentials
import dev.ide.vcs.VcsException
import dev.ide.vcs.VcsMessage
import dev.ide.vcs.VcsProgress
import dev.ide.vcs.VcsText
import org.eclipse.jgit.lib.EmptyProgressMonitor
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Adapts JGit's push/fetch progress callbacks onto the neutral [VcsProgress] the UI observes. */
internal class GitProgressMonitor(private val progress: VcsProgress) : EmptyProgressMonitor() {
    private var task: String = ""
    private var total: Int = -1
    private var done: Int = 0

    override fun beginTask(title: String?, totalWork: Int) {
        task = title.orEmpty()
        total = if (totalWork > 0) totalWork else -1
        done = 0
        progress.update(task, 0, total)
    }

    override fun update(completed: Int) {
        done += completed
        progress.update(task, done, total)
    }

    override fun endTask() {
        if (task.isNotEmpty()) progress.update(task, if (total > 0) total else done, total)
        task = ""
    }
}

/** Map neutral credentials onto JGit's provider, which carries both forms as HTTP basic auth. */
internal fun VcsCredentials?.toJGit(): CredentialsProvider? = when (this) {
    null, VcsCredentials.Anonymous -> null
    is VcsCredentials.Token -> UsernamePasswordCredentialsProvider(username, token)
    is VcsCredentials.UserPassword -> UsernamePasswordCredentialsProvider(username, password)
}

/** The most specific message in a cause chain, so a wrapped transport error still reads usefully. */
internal fun Throwable.reason(): String {
    var cause: Throwable? = this
    var best = ""
    while (cause != null) {
        val message = cause.message?.trim()
        if (!message.isNullOrEmpty()) best = message
        cause = cause.cause
    }
    return best.ifEmpty { this::class.java.simpleName }
}

/**
 * Wrap a JGit failure in the right neutral exception. An authentication refusal becomes [VcsAuthException] so
 * the UI can offer sign-in, and a network failure becomes something the user can act on; anything else keeps
 * the transport's own words behind [prefix]. [host] names the server in a network message when known.
 *
 * Only a [network] call can be an authentication failure. A local one that reads "Permission denied" is the
 * file system refusing a write (Android's EACCES on shared storage), and offering sign-in for it sends the user
 * after the wrong problem.
 */
internal fun Throwable.asVcsFailure(
    prefix: VcsText,
    host: String? = null,
    network: Boolean = true,
    probe: NetworkProbe = NetworkProbe.System,
): Exception {
    val reason = reason()
    if (network && looksLikeAuthFailure(reason)) {
        return VcsAuthException(msg(VcsMessage.AUTH_FAILED, prefix), this)
    }
    networkFailureText(this, host, probe)?.let { return VcsException(it, this) }
    // The reason is JGit's or the platform's own wording, so it is carried as given rather than translated.
    return VcsException(msg(VcsMessage.WITH_REASON, prefix, VcsText.literal(reason)), this)
}

/** Shorthand for [VcsText.of], which nearly every engine message goes through. */
internal fun msg(message: VcsMessage, vararg args: Any): VcsText = VcsText.of(message, *args)

/**
 * An actionable message for a failure that is about the network rather than about Git or the forge, or null
 * when it is something else. Android reports a DNS miss as a raw `android_getaddrinfo failed: EAI_NODATA`,
 * which tells a user nothing and hides the one thing they can do about it.
 */
internal fun networkFailureText(
    failure: Throwable,
    host: String? = null,
    probe: NetworkProbe = NetworkProbe.System,
): VcsText? {
    val server: Any = host?.takeIf { it.isNotBlank() } ?: msg(VcsMessage.THE_SERVER)
    var cause: Throwable? = failure
    while (cause != null) {
        when (cause) {
            // A name that does not resolve has two very different fixes, and the platform's error does not tell
            // them apart: a phone with no connection, or a network that answers for every site but this one
            // (Private DNS, a VPN or ad-blocking app, an IPv6-only network for a host with no IPv6 address).
            is UnknownHostException -> return when (probe.otherHostsResolve()) {
                true -> msg(VcsMessage.NET_HOST_BLOCKED, server)
                false -> msg(VcsMessage.NET_OFFLINE)
                null -> msg(VcsMessage.NET_UNREACHABLE, server)
            }
            is SocketTimeoutException -> return msg(VcsMessage.NET_TIMEOUT, server)
            is ConnectException -> return msg(VcsMessage.NET_CONNECT, server)
            is SSLException -> return msg(VcsMessage.NET_TLS, server)
        }
        cause = cause.cause
    }
    return null
}

/** [networkFailureText] in English. */
internal fun networkFailureMessage(
    failure: Throwable,
    host: String? = null,
    probe: NetworkProbe = NetworkProbe.System,
): String? = networkFailureText(failure, host, probe)?.english

/**
 * After a host failed to resolve, whether other well-known hosts do: true when one does, false when none does,
 * null when the check could not tell in time. Only ever asked on a failure path, which is a background thread.
 */
internal fun interface NetworkProbe {
    fun otherHostsResolve(): Boolean?

    companion object {
        /** Several unrelated hosts, so one that a network happens to block does not read as "offline". */
        private val HOSTS = listOf("google.com", "cloudflare.com", "microsoft.com")
        private const val WAIT_MS = 3_000L

        private val lookups = java.util.concurrent.Executors.newCachedThreadPool { r ->
            Thread(r, "vcs-dns-probe").apply { isDaemon = true }
        }

        /** Resolves [HOSTS] through the platform resolver, the same one the failed call went through. */
        val System = NetworkProbe {
            val service = java.util.concurrent.ExecutorCompletionService<Boolean>(lookups)
            HOSTS.forEach { name ->
                service.submit {
                    try {
                        java.net.InetAddress.getAllByName(name).isNotEmpty()
                    } catch (_: UnknownHostException) {
                        false
                    }
                }
            }
            val deadline = java.lang.System.nanoTime() + WAIT_MS * 1_000_000
            var failed = 0
            repeat(HOSTS.size) {
                val left = deadline - java.lang.System.nanoTime()
                if (left <= 0) return@NetworkProbe null
                val done = service.poll(left, java.util.concurrent.TimeUnit.NANOSECONDS) ?: return@NetworkProbe null
                val resolved = runCatching { done.get() }.getOrNull() ?: return@NetworkProbe null
                if (resolved) return@NetworkProbe true
                failed++
            }
            if (failed == HOSTS.size) false else null
        }
    }
}

private val AUTH_MARKERS = listOf(
    "not authorized",
    "authentication is required",
    "authentication not supported",
    "no credentialsprovider",
    "invalid credentials",
    "unauthorized",
    "forbidden",
    // How JGit words an HTTP 403 on push: "git-receive-pack not permitted on '<url>'", which is what GitHub
    // answers for a token without write access to the repository.
    "not permitted",
    "permission denied",
    "auth fail",
)

/** A bare 401 or 403 status, not those digits inside an object id, a byte count, or a file name. */
private val AUTH_STATUS = Regex("""(?<![\w.])40[13](?![\w.])""")

private fun looksLikeAuthFailure(reason: String): Boolean {
    val lower = reason.lowercase()
    return AUTH_MARKERS.any { it in lower } || AUTH_STATUS.containsMatchIn(lower)
}

/**
 * [url] with any `user:secret@` part removed, for messages and records. People paste clone URLs with a token
 * embedded (`https://ghp_x@github.com/...`), and that must not end up in an error, a log, or project metadata.
 */
fun redactUrl(url: String): String = url.replace(Regex("""(://)[^/@\s]+@"""), "\$1")
