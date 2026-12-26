package dev.phrasematch.android.network

import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.WireJson
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

// The shared JSON request exchange (GH-354): the request deadline, the
// cancellation tie to `Call.cancel`, the I/O failure ladder, and the response
// verification the JSON clients all run, in one place, so a transport fix
// reaches every client. The card transport, the identity client, the
// community client and the sense client each hold a [JsonExchange] instead of
// declaring their own copy.

/** One JSON client's request exchange: [configuration] supplies the endpoint
 *  used to build route URLs and the request deadline every operation runs
 *  under, and [httpClient] is the transport the calls are made on. Every
 *  method is safe to share by one client across its routes. */
internal class JsonExchange(
    private val configuration: ClientConfiguration,
    private val httpClient: OkHttpClient,
) {

    // ---- exchange ----------------------------------------------------------

    /** Runs one request under the operation deadline and hands the response
     *  to [handle], which owns closing it (`response.use`). The call is
     *  cancelled when the calling coroutine is cancelled, and every response
     *  is closed on every path. */
    suspend fun <T> send(request: Request, handle: (Response) -> T): T =
        try {
            withTimeout(configuration.requestDeadline) {
                suspendCancellableCoroutine { continuation ->
                    val call = httpClient.newCall(request)
                    // Coroutine cancellation is tied to Call.cancel —
                    // cancelling the caller closes the active operation.
                    continuation.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, failure: IOException) {
                            if (continuation.isActive) {
                                continuation.resumeWith(Result.failure(classify(failure)))
                            }
                        }

                        override fun onResponse(call: Call, response: Response) {
                            if (!continuation.isActive) {
                                response.close()
                                return
                            }
                            val result = try {
                                Result.success(handle(response))
                            } catch (failure: ClientFailure) {
                                Result.failure(failure)
                            } catch (failure: SerializationException) {
                                Result.failure(ClientFailure.InvalidResponse)
                            } catch (failure: IOException) {
                                Result.failure(classify(failure))
                            }
                            continuation.resumeWith(result)
                        }
                    })
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            // This operation's own deadline expired. An outer cancellation of
            // the calling coroutine (which also surfaces as a timeout-shaped
            // cancellation here) propagates unchanged instead.
            if (!coroutineContext.isActive) throw timeout else throw ClientFailure.Timeout
        }

    /** Maps an OkHttp I/O failure onto the typed failure surface. The call
     *  timeout and a socket read timeout are both [ClientFailure.Timeout];
     *  an unrelated [InterruptedIOException] is [ClientFailure.Interrupted];
     *  a host that does not resolve, a refused connection, and a missing
     *  route are [ClientFailure.Unreachable]; anything else that broke the
     *  socket mid-exchange is [ClientFailure.Disconnected]. */
    private fun classify(failure: IOException): ClientFailure = when (failure) {
        is SocketTimeoutException -> ClientFailure.Timeout
        is InterruptedIOException ->
            if (failure.message?.contains("timeout", ignoreCase = true) == true) {
                ClientFailure.Timeout
            } else {
                ClientFailure.Interrupted
            }

        is UnknownHostException,
        is ConnectException,
        is NoRouteToHostException,
        is PortUnreachableException,
        -> ClientFailure.Unreachable

        else -> ClientFailure.Disconnected
    }

    // ---- response verification ---------------------------------------------

    /** Returns the response body's text when the response is the exact
     *  [expectedStatus] this route answers 2xx with. Any other non-success
     *  status is [ClientFailure.Http] (the status is the verdict; the
     *  envelope error rides along when the body carries a recognized code);
     *  a 2xx with the wrong status is [ClientFailure.InvalidResponse]. */
    fun successBody(response: Response, expectedStatus: Int): String {
        if (!response.isSuccessful) {
            throw ClientFailure.Http(response.code, readError(response))
        }
        if (response.code != expectedStatus) throw ClientFailure.InvalidResponse
        return response.body.string()
    }

    /** The failure body's envelope error. A body that cannot be read carries
     *  none, so the status already received is still reported. */
    fun readError(response: Response): ApiError? = try {
        decodeError(response.body.string())
    } catch (failure: IOException) {
        null
    }

    /** The envelope error when the failure body carries one this contract
     *  recognizes. A redirect, an empty body, or a code outside the
     *  envelopeError set (such as `unauthorized`) carries no decodable
     *  error; the status alone is the verdict. */
    private fun decodeError(text: String): ApiError? = try {
        WireJson.decodeError(text)
    } catch (failure: Exception) {
        null
    }

    /** Throws [ClientFailure.Http] with the decoded envelope error (or null)
     *  for any non-success status — including a 3xx, which the shared client
     *  never follows. */
    fun requireSuccess(response: Response) {
        if (!response.isSuccessful) {
            throw ClientFailure.Http(response.code, readError(response))
        }
    }

    // ---- request building ----------------------------------------------------

    /** [path] appended to the endpoint's path prefix with
     *  `addEncodedPathSegments` — never `resolve`, so the prefix survives. */
    fun pathUrl(path: String): HttpUrl = configuration.endpoint.baseUrl.newBuilder()
        .addEncodedPathSegments(path)
        .build()
}

/** The zero-byte request body of the routes that take a body without
 *  content — the two no-body creation POSTs and the like's PUT. Sent once:
 *  a retrying transport layer can never duplicate it. */
internal object EmptyOneShotBody : RequestBody() {
    override fun contentType(): MediaType? = null
    override fun contentLength(): Long = 0L

    override fun isOneShot(): Boolean = true

    override fun writeTo(sink: BufferedSink) = Unit
}