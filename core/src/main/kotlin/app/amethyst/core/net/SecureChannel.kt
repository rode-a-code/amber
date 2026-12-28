package app.amethyst.core.net

import app.amethyst.core.engine.NotSentException
import app.amethyst.core.engine.Problem
import app.amethyst.core.engine.ServerProviders
import app.amethyst.core.engine.SttFailure
import app.amethyst.core.privacy.AttestationFailure
import app.amethyst.core.privacy.AttestationResult
import app.amethyst.core.privacy.AttestationVerifier
import app.amethyst.core.privacy.TrustLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Sends requests to one service and says what each one earned.
 *
 * Without a verifier it is a plain transport at [plainTrust]. With one it is strict: a request
 * goes out only over a connection pinned to the TLS key a fresh attestation endorsed, and only
 * that earns ENCLAVE_VERIFIED. A rotated enclave key is verified afresh once; if the enclave
 * cannot be verified, nothing is sent - someone who picked an enclave did so to keep their
 * voice and text off ordinary servers, and quietly downgrading to plain HTTPS would break
 * exactly that.
 *
 * Shared by speech recognition and text cleanup, so both reach the enclave the same way.
 */
class SecureChannel(
    private val baseUrl: String,
    /** The service as the messages name it ("Tinfoil"). */
    val displayName: String,
    private val transport: HttpTransport,
    private val verifier: AttestationVerifier?,
    private val plainTrust: TrustLevel,
    /**
     * Where the HEAD of [answersWithin] waits for any answer, on real time: a client's call
     * timeout cannot end a DNS lookup that blocks, and the caller's dispatcher may run on a
     * virtual clock (a test).
     */
    private val realTime: CoroutineDispatcher = Dispatchers.Default,
) {

    class Sent(val response: HttpResponse, val trust: TrustLevel)

    /** [host] is the attested host a pinned route may talk to; null for a plain route. */
    private class Route(val transport: HttpTransport, val trust: TrustLevel, val host: String? = null)

    /** [what] is the payload the messages name: the recording, or a text for the cleanup. */
    suspend fun send(request: HttpRequest, what: Problem.Payload = Problem.Payload.RECORDING): Result<Sent> {
        var route = route(forceFresh = false, what).getOrElse { return Result.failure(it) }
        route.host?.let { attested ->
            if (!reaches(route, request.url)) {
                val target = runCatching { URI(request.url) }.getOrNull()
                return Result.failure(
                    SttFailure(
                        problem = Problem.NotToVerifiedEnclave(what),
                        technical = "request ${target?.scheme}://${target?.host}, attested $attested",
                    ),
                )
            }
        }
        return try {
            val response = try {
                route.transport.execute(request)
            } catch (e: SSLPeerUnverifiedException) {
                // The server's key is not the attested one. Enclaves rotate their keys, so
                // verify afresh once; if the new proof does not match either, give up.
                if (verifier == null) throw e
                route = route(forceFresh = true, what).getOrElse { return Result.failure(it) }
                route.transport.execute(request)
            }
            Result.success(Sent(response, route.trust))
        } catch (e: SSLPeerUnverifiedException) {
            Result.failure(
                SttFailure(
                    problem = Problem.EnclaveKeyMismatch(displayName, what),
                    technical = "pin mismatch: ${Redact.text(e.message)}",
                    cause = e,
                ),
            )
        } catch (e: CleartextRefusedException) {
            Result.failure(SttFailure(problem = Problem.UnencryptedRefused, technical = "cleartext refused: ${e.detail}", cause = e))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(
                SttFailure(
                    // The call's own time limit; a socket timeout means no connection at all.
                    problem = if (e is java.io.InterruptedIOException && e !is java.net.SocketTimeoutException) {
                        Problem.NoAnswerInTime(displayName)
                    } else {
                        Problem.NoConnection(displayName)
                    },
                    technical = Redact.text(e.toString()),
                    cause = e,
                ),
            )
        }
    }

    /** The current attestation, or null without a verifier. */
    suspend fun attestation(): AttestationResult? = verifier?.let { verify(it, forceFresh = false) }

    /**
     * Opens the connection a request to [url] would take, while the user is still speaking, so
     * the request after the stop does not also pay for DNS, TCP and TLS - nor, for an enclave,
     * for the attestation, which is verified first; the connection is then opened through the
     * pinned client, exactly as a request would be. A HEAD with no Authorization header and no
     * payload: whatever the server answers, the connection is open and kept for the request.
     * An Amber PC or Amber Server carries its key in the address's path, so the HEAD carries it
     * there too - to the server it belongs to, as every request does. True when the connection
     * is open; a failure - a proof whose key cannot be pinned included - is silent, never
     * thrown, and changes nothing: the request opens its own connection, and an enclave that
     * cannot be verified is refused there, as always. [url] is never logged.
     *
     * How long it may take is the server's: a public provider's connection is up in a second
     * or it is not coming ([WARM_UP_TIMEOUT_MS]); the user's own server may sit behind a
     * Tailscale tunnel that wakes on the first packet, so it gets [PRIVATE_WARM_UP_TIMEOUT_MS]
     * - most of a short dictation, which is what the warm-up is for. No request waits for a
     * warm-up: the one to an own server asks the server itself first ([answersWithin]).
     */
    suspend fun warmUp(url: String): Boolean = try {
        val route = route(forceFresh = false, what = Problem.Payload.RECORDING).getOrNull()
        if (route == null || !reaches(route, url)) {
            false
        } else {
            val private = ServerProviders.isPrivateHost(runCatching { URI(url).host }.getOrNull())
            route.transport.execute(HttpRequest(method = "HEAD", url = url, timeoutMs = if (private) PRIVATE_WARM_UP_TIMEOUT_MS else WARM_UP_TIMEOUT_MS))
            true
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /**
     * Whether the server at [url] answers at all within [timeoutMs] - one budget for the whole
     * of it, DNS, every address the name resolved to and a retry on a fresh connection included,
     * counted on [realTime] (a client's call timeout ends a connect or a read, not a lookup
     * that blocks): a HEAD to the API root, as [warmUp] sends it, with no key and no audio.
     * Any HTTP answer counts: the connection is up and kept in the pool for the request that
     * follows, which then goes out under its own limits, however slow the server is. No answer
     * in time, or no connection: the connections this client keeps idle are dropped - a pooled
     * one that died would else be taken for good by the next request - and the result fails as
     * never sent ([NotSentException]), so a model on the phone may start at once. Plain http
     * refused is what it is in [send], a setting to fix, and a cancel of the caller stays a
     * cancel. [url] is never logged.
     *
     * A hanging connect or read is ended by the request's own limit, [HttpRequest.timeoutMs]:
     * the client tears the call down itself, its connection released before the failure comes
     * back, so the drop finds it. The wait here ends a little later ([ANSWER_GRACE_MS]) and
     * only what no client can end - a lookup that blocks - by cancelling the call.
     */
    suspend fun answersWithin(url: String, timeoutMs: Long): Result<Unit> {
        val route = route(forceFresh = false, what = Problem.Payload.RECORDING).getOrElse { return Result.failure(it) }
        if (!reaches(route, url)) {
            val target = runCatching { URI(url) }.getOrNull()
            return Result.failure(
                SttFailure(problem = Problem.NotToVerifiedEnclave(Problem.Payload.RECORDING), technical = "HEAD ${target?.scheme}://${target?.host}"),
            )
        }
        var why: Exception? = null
        val answered = try {
            withContext(realTime) {
                withTimeoutOrNull(timeoutMs + ANSWER_GRACE_MS) {
                    route.transport.execute(HttpRequest(method = "HEAD", url = url, timeoutMs = timeoutMs))
                } != null
            }
        } catch (e: CleartextRefusedException) {
            return Result.failure(SttFailure(problem = Problem.UnencryptedRefused, technical = "cleartext refused: ${e.detail}", cause = e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            why = e
            false
        }
        if (answered) return Result.success(Unit)
        route.transport.evictIdleConnections()
        // What went wrong, for the log: the exception's own words, redacted.
        val said = why?.let { Redact.text(it.toString()) } ?: "no answer within $timeoutMs ms"
        return Result.failure(
            SttFailure(
                problem = Problem.NoConnection(displayName),
                technical = "HEAD within $timeoutMs ms: $said - nothing was sent",
                cause = NotSentException(said),
            ),
        )
    }

    /** Whether [url] may go over [route]: anywhere on a plain one, only to the attested host over https on a pinned one. */
    private fun reaches(route: Route, url: String): Boolean {
        val attested = route.host ?: return true
        val target = runCatching { URI(url) }.getOrNull()
        return target?.scheme == "https" && attested.equals(target.host, ignoreCase = true)
    }

    private suspend fun route(forceFresh: Boolean, what: Problem.Payload): Result<Route> {
        val verifier = verifier ?: return Result.success(Route(transport, plainTrust))

        val result = verify(verifier, forceFresh)
        val proof = result.proof
        if (!result.verified || proof == null) {
            return Result.failure(
                SttFailure(
                    problem = if (result.unreachable) {
                        Problem.NoConnection(displayName)
                    } else {
                        Problem.EnclaveNotVerified(displayName, what)
                    },
                    technical = "attestation: ${result.detail}",
                    // Offline is offline, enclave or not: a model on the phone may take over.
                    cause = if (result.unreachable) NotSentException(result.detail) else null,
                ),
            )
        }
        val host = runCatching { URI(baseUrl.trim()).host }.getOrNull()
        if (!proof.host.equals(host, ignoreCase = true)) {
            return Result.failure(
                SttFailure(
                    problem = Problem.EnclaveOtherAddress,
                    technical = "attested ${proof.host}, endpoint $host",
                ),
            )
        }
        val pinnable = transport as? PinnableTransport
            ?: return Result.failure(
                SttFailure(
                    problem = Problem.EnclaveCannotBind,
                    technical = "transport ${transport::class.simpleName} cannot pin",
                ),
            )
        return Result.success(Route(pinnable.pinnedTo(proof.host, proof.tlsKeySha256Hex), TrustLevel.ENCLAVE_VERIFIED, proof.host))
    }

    private suspend fun verify(verifier: AttestationVerifier, forceFresh: Boolean): AttestationResult =
        try {
            verifier.verify(baseUrl, forceFresh)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AttestationResult(
                false,
                "Verification failed: ${e.message}",
                unreachable = e is java.io.IOException,
                failure = if (e is java.io.IOException) AttestationFailure.Unavailable else AttestationFailure.Failed,
            )
        }

    companion object {
        /**
         * A warm-up that takes longer is no help to the request it is for - and on a dead
         * network it must give way to the real upload soon (see [ConnectionWarmUp.Pool]).
         */
        const val WARM_UP_TIMEOUT_MS = 5_000L

        /**
         * The user's own server, which may sit behind a Tailscale tunnel that wakes on the
         * first packet: the warm-up may take most of a short dictation.
         */
        const val PRIVATE_WARM_UP_TIMEOUT_MS = 15_000L
    }
}

/** How much later than the request's own limit [SecureChannel.answersWithin] gives up on its own. */
private const val ANSWER_GRACE_MS = 250L
