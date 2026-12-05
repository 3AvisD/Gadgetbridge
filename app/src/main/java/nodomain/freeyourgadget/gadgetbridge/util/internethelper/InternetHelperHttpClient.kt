package nodomain.freeyourgadget.gadgetbridge.util.internethelper

import android.os.ParcelFileDescriptor
import android.os.RemoteException
import nodomain.freeyourgadget.gadgetbridge.GBApplication
import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.internethelper.aidl.http.HttpRequest
import nodomain.freeyourgadget.internethelper.aidl.http.HttpResponse
import nodomain.freeyourgadget.internethelper.aidl.http.IHttpCallback
import nodomain.freeyourgadget.internethelper.aidl.http.IHttpService
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * An HTTP response from [InternetHelperHttpClient]. The header names are in lower case.
 * Close it to release the body and the binding to the Internet Helper.
 */
class InternetHelperHttpResponse internal constructor(
    val status: Int,
    val headers: Map<String, String>,
    val body: InputStream,
    private val binding: InternetHelperBinding<IHttpService>,
) : Closeable {
    override fun close() {
        try {
            body.close()
        } finally {
            binding.unbind()
        }
    }
}

/**
 * A blocking HTTP client of the Internet Helper that can send requests on a given network.
 */
object InternetHelperHttpClient {
    private val LOG: Logger = LoggerFactory.getLogger(InternetHelperHttpClient::class.java)

    private const val ACTION = "nodomain.freeyourgadget.internethelper.HttpService"
    private const val MIN_VERSION_NETWORK = 2

    /**
     * Sends a GET request and blocks until the response headers arrive. The network request id
     * selects the Wi-Fi network from [InternetHelperWifiConnection]. A null network request id
     * selects the default network.
     */
    @JvmStatic
    @Throws(IOException::class, InterruptedException::class)
    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        networkRequestId: String? = null,
        timeoutMs: Long = 30_000L,
    ): InternetHelperHttpResponse {
        return request(
            url = url,
            method = HttpRequest.Method.GET,
            headers = headers,
            networkRequestId = networkRequestId,
            timeoutMs = timeoutMs,
        )
    }

    /**
     * Sends an arbitrary HTTP request and blocks until the response headers arrive.
     *
     * The request body, if any, is streamed to the Internet Helper through a pipe. The
     * response body is kept open and must be consumed and closed by the caller.
     */
    @JvmStatic
    @Throws(IOException::class, InterruptedException::class)
    fun request(
        url: String,
        method: HttpRequest.Method,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        allowInsecure: Boolean = false,
        networkRequestId: String? = null,
        timeoutMs: Long = 30_000L,
        bodyTimeoutMs: Long? = null,
    ): InternetHelperHttpResponse {
        val binding = InternetHelperBinding.bind(ACTION, { IHttpService.Stub.asInterface(it) })
        try {
            return send(binding, url, method, headers, body, allowInsecure, networkRequestId, timeoutMs, bodyTimeoutMs)
        } catch (e: InterruptedException) {
            binding.unbind()
            throw e
        } catch (e: Exception) {
            binding.unbind()
            throw e as? IOException ?: InternetHelperException(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun send(
        binding: InternetHelperBinding<IHttpService>,
        url: String,
        method: HttpRequest.Method,
        headers: Map<String, String>,
        body: ByteArray?,
        allowInsecure: Boolean,
        networkRequestId: String?,
        timeoutMs: Long,
        bodyTimeoutMs: Long?,
    ): InternetHelperHttpResponse {
        val bodyDeadline = bodyTimeoutMs?.let { System.currentTimeMillis() + it }
        val latch = CountDownLatch(1)
        val lock = Any()
        var abandoned = false
        var result: HttpResponse? = null
        var error: String? = null
        val callback = object : IHttpCallback.Stub() {
            override fun onResponse(response: HttpResponse) {
                synchronized(lock) {
                    if (abandoned) {
                        LOG.debug("Closing the late response to {} {}", method, url)
                        response.body?.close()
                        return
                    }
                    result = response
                }
                latch.countDown()
            }

            override fun onException(message: String?) {
                error = message ?: "HTTP request failed"
                latch.countDown()
            }
        }

        val pipe = if (body != null) ParcelFileDescriptor.createPipe() else null
        val request = HttpRequest(url, method, headers, pipe?.get(0), allowInsecure)
        val writer = if (pipe != null && body != null) {
            thread(name = "InternetHelperRequestBody", isDaemon = true) {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                        output.write(body)
                    }
                } catch (e: IOException) {
                    // This is expected when the Helper rejects the request early.
                    LOG.debug("Failed to write request body for {} {}", method, url, e)
                }
            }
        } else {
            null
        }

        try {
            if (networkRequestId == null) {
                binding.service.send(request, callback)
            } else {
                val version = binding.service.version()
                LOG.debug("Internet Helper HTTP service version {}", version)
                if (version < MIN_VERSION_NETWORK) {
                    LOG.error("Internet Helper HTTP service version {} is older than {}", version, MIN_VERSION_NETWORK)
                    throw InternetHelperException(
                        GBApplication.getContext().getString(R.string.internet_helper_error_old_version)
                    )
                }
                binding.service.sendOnNetwork(request, networkRequestId, callback)
            }
        } catch (e: RemoteException) {
            LOG.error("Failed to send {} {}", method, url, e)
            throw InternetHelperException(e.message ?: "Failed to send $method $url")
        } finally {
            try {
                pipe?.get(0)?.close()
            } catch (e: IOException) {
                LOG.debug("Failed to close request body pipe for {} {}", method, url, e)
            }
        }

        fun abandon() {
            synchronized(lock) {
                abandoned = true
                result?.body?.close()
            }
            try {
                // Release the write end so a writer blocked in write() can exit.
                pipe?.get(1)?.close()
            } catch (e: IOException) {
                LOG.debug("Failed to close request body write end for {} {}", method, url, e)
            }
            writer?.interrupt()
            try {
                writer?.join(1_000L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        // The Internet Helper does not cancel a request - it writes the body into the pipe until the pipe is
        // closed. The body of an abandoned request must be closed, otherwise the Internet Helper will run
        // out of threads.
        val answered = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            LOG.debug("Interrupted while waiting for {} {}", method, url)
            abandon()
            throw e
        }
        if (!answered) {
            LOG.error("Timeout after {} ms for {} {}", timeoutMs, method, url)
            abandon()
            throw InternetHelperException("Timeout for $method $url")
        }
        error?.let {
            LOG.error("{} {} failed: {}", method, url, it)
            throw InternetHelperException(it)
        }
        val r = result!!
        LOG.debug("{} {} returned {} {}", method, url, r.status, r.headers)
        try {
            writer?.join(1_000L)
        } catch (e: InterruptedException) {
            abandon()
            Thread.currentThread().interrupt()
            throw e
        }
        val responseBody = r.body?.let { ParcelFileDescriptor.AutoCloseInputStream(it) } ?: ByteArrayInputStream(ByteArray(0))
        val boundedBody = bodyDeadline?.let { DeadlineInputStream(responseBody, it) } ?: responseBody
        return InternetHelperHttpResponse(r.status, r.headers, boundedBody, binding)
    }
}

private class DeadlineInputStream(
    delegate: InputStream,
    private val deadlineMillis: Long,
) : FilterInputStream(delegate) {
    private fun checkDeadline() {
        if (System.currentTimeMillis() > deadlineMillis) {
            throw IOException("Response body read timed out")
        }
    }

    override fun read(): Int {
        checkDeadline()
        return super.read()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        checkDeadline()
        return super.read(b, off, len)
    }
}
