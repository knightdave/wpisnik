package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.errors.NoRemoteRepositoryException
import org.eclipse.jgit.errors.PackProtocolException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

sealed class GitError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class NoConnection(cause: Throwable?) : GitError("no connection", cause)
    class AuthRefused(cause: Throwable?) : GitError("sign-in refused", cause)
    class HostKeyRejected(val offer: HostKeyOffer) : GitError("host key rejected")
    class NoSuchRepository(cause: Throwable?) : GitError("repository not found", cause)
    class NoFilter : GitError("server cannot filter")
    class PushRefused(val serverMessage: String) : GitError("push refused: $serverMessage")
    class NotLocal(val path: String) : GitError("not downloaded: $path")
    class Redirected(val target: String) : GitError("redirected to $target")
    class Unexpected(cause: Throwable) : GitError("unexpected", cause)
}

internal fun Throwable.toGitError(rejected: HostKeyOffer?, redirect: String?): GitError {
    if (this is GitError) return this
    if (rejected != null) return GitError.HostKeyRejected(rejected)
    if (redirect != null) return GitError.Redirected(redirect)
    for (failure in causeChain()) {
        val text = failure.message.orEmpty()
        when {
            failure is GitError -> return failure
            failure is PackProtocolException && "filter requires server to advertise that capability" in text ->
                return GitError.NoFilter()
            failure is NoRemoteRepositoryException || failure is NotSmartHttp ||
                "does not appear to be a git repository" in text -> return GitError.NoSuchRepository(this)
            "not authorized" in text || "Authentication is required" in text ||
                "authentication not supported" in text || "No more authentication methods available" in text ->
                return GitError.AuthRefused(this)
            failure is ConnectException || failure is UnknownHostException ||
                failure is NoRouteToHostException || failure is SocketTimeoutException ->
                return GitError.NoConnection(this)
        }
    }
    return GitError.Unexpected(this)
}

internal fun Throwable.causeChain(): Sequence<Throwable> = sequence {
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    var failure: Throwable? = this@causeChain
    while (failure != null && seen.add(failure)) {
        yield(failure)
        failure = failure.cause
    }
}
