package io.nekohasekai.sagernet.update

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.app
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import javax.net.ssl.SSLException
import kotlin.coroutines.coroutineContext

/** Each operation starts over at the original HTTPS URL. Only transport failures cross the route boundary. */
internal class UpdateTransport(
    private val select: suspend (previous: String, failure: String, status: Int) -> Attempt?,
) {
    class Attempt(val route: String, val client: OkHttpClient)

    private class Failure(val kind: String, val status: Int, cause: IOException) : IOException(cause.message, cause)

    suspend fun <T> get(
        request: Request,
        guard: () -> Unit = {},
        consume: (Response, InputStream) -> T,
    ): T {
        require(request.url.isHttps)
        coroutineContext.ensureActive()
        val first = select("", "", 0) ?: throw IOException(app.getString(R.string.request_tunnel_unavailable))
        try {
            guard()
            return execute(first, request, consume)
        } catch (e: Failure) {
            coroutineContext.ensureActive()
            if (first.route != "tunnel") throw e
            val second = select(first.route, e.kind, e.status) ?: throw e
            if (second.route != "direct") throw e
            guard()
            return execute(second, request, consume)
        }
    }

    // All callers run on Dispatchers.IO. Keep the cancellation hook until the last byte has been consumed,
    // and finish closing the response and any output file before returning to the caller.
    private suspend fun <T> execute(attempt: Attempt, request: Request, consume: (Response, InputStream) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = attempt.client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(runCatching {
                continuation.context.ensureActive()
                network { call.execute() }.use { response ->
                    if (!response.isSuccessful && !(response.code == 304 && request.header("If-None-Match") != null)) {
                        throw Failure("http", response.code, IOException("HTTP ${response.code}"))
                    }
                    val input = response.body.byteStream()
                    consume(response, object : FilterInputStream(input) {
                        override fun read(): Int = network { super.read() }
                        override fun read(b: ByteArray, off: Int, len: Int): Int = network { super.read(b, off, len) }
                    })
                }
            })
        }

    // Never classify local storage, validation, TLS rejection, or a redirect loop as a broken transfer.
    private inline fun <T> network(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        if (e is SSLException || e is ProtocolException && !e.message.orEmpty().contains("unexpected end of stream")) throw e
        throw Failure("network", 0, e)
    }
}
