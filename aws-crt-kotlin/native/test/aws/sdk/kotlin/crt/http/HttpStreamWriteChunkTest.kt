/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.crt.http

import aws.sdk.kotlin.crt.Allocator
import aws.sdk.kotlin.crt.AsyncShutdown
import aws.sdk.kotlin.crt.Closeable
import aws.sdk.kotlin.crt.CrtRuntimeException
import aws.sdk.kotlin.crt.CrtTest
import aws.sdk.kotlin.crt.awsAssertOpSuccess
import aws.sdk.kotlin.crt.io.*
import aws.sdk.kotlin.crt.use
import kotlinx.cinterop.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import libcrt.*
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/**
 * Regression tests for the `writeChunk` user data being disposed before CRT invokes the chunk's completion callback.
 */
class HttpStreamWriteChunkTest : CrtTest() {
    @OptIn(NativeRuntimeApi::class)
    @Test
    fun chunkCallbackAfterGcResumesWriter() = withStalledStream { listener, stream ->
        stream.activate()

        // A separate scope, because a writer that never resumes can't be cancelled and would block runBlocking.
        // UNDISPATCHED returns only after writeChunk has handed the chunk to CRT and suspended.
        val write = CoroutineScope(Job()).async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { stream.writeChunk(ByteArray(CHUNK_SIZE), isFinalChunk = false) }
        }

        // While the chunk is in flight, CRT's user data must be the only thing keeping the request alive
        repeat(3) { GC.collect() }

        // Resets the queued connection, so CRT completes the chunk with an error
        listener.close()

        val result = withTimeoutOrNull(10.seconds) { write.await() }
        assertNotNull(result, "writeChunk never resumed")
        assertIs<HttpException>(result.exceptionOrNull())
    }

    @Test
    fun failedSubmitThrowsCrtError() = withStalledStream { _, stream ->
        val ex = assertFailsWith<CrtRuntimeException> {
            stream.writeChunk(ByteArray(1), isFinalChunk = false)
        }
        assertEquals(AWS_ERROR_HTTP_STREAM_NOT_ACTIVATED.toInt(), ex.errorCode)
    }

    /**
     * Run [block] with a chunked PUT stream, not yet activated, whose connection is queued on a [StalledListener]
     */
    private fun withStalledStream(block: suspend (StalledListener, HttpStream) -> Unit) = runBlocking {
        // shortcut: a Network.framework listener gets its port only once it accepts, so skip Apple targets that use it
        if (aws_socket_get_default_impl_type() == AWS_SOCKET_IMPL_APPLE_NETWORK_FRAMEWORK) return@runBlocking

        StalledListener().use { listener ->
            EventLoopGroup(1).closeAndAwait { elg ->
                HostResolver(elg).closeAndAwait { hr ->
                    ClientBootstrap(elg, hr).closeAndAwait { bootstrap ->
                        val options = HttpClientConnectionManagerOptions.build {
                            uri = Uri.parse("http://127.0.0.1:${listener.port}")
                            clientBootstrap = bootstrap
                            socketOptions = SocketOptions()
                        }
                        HttpClientConnectionManager(options).closeAndAwait { manager ->
                            withTimeout(5.seconds) { manager.acquireConnection() }.use { conn ->
                                val request = HttpRequest.build {
                                    method = "PUT"
                                    encodedPath = "/"
                                    headers {
                                        append("Host", "127.0.0.1:${listener.port}")
                                        append("Transfer-Encoding", "chunked")
                                    }
                                }
                                conn.makeRequest(request, NoopResponseHandler).use { stream ->
                                    block(listener, stream)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Run [block], then close this resource and wait for it to shut down. If [block] throws, a shutdown timeout is ignored
 * so it doesn't hide the original failure.
 */
private suspend inline fun <T, R> T.closeAndAwait(block: (T) -> R): R where T : Closeable, T : AsyncShutdown {
    val result = try {
        block(this)
    } catch (t: Throwable) {
        close()
        withTimeoutOrNull(5.seconds) { waitForShutdown() }
        throw t
    }
    close()
    withTimeout(5.seconds) { waitForShutdown() }
    return result
}

// Assumes the host's loopback send and receive buffers together hold less than this
private const val CHUNK_SIZE = 32 * 1024 * 1024

private object NoopResponseHandler : HttpStreamResponseHandler {
    override fun onResponseHeaders(stream: HttpStream, responseStatusCode: Int, blockType: Int, nextHeaders: List<HttpHeader>?) { }
    override fun onResponseComplete(stream: HttpStream, errorCode: Int) { }
}

/**
 * A TCP socket on 127.0.0.1 that listens but never accepts. The OS completes connections into its backlog and buffers
 * what they send until the buffers fill. Closing it resets the queued connections.
 */
private class StalledListener : Closeable {
    private val socket = Allocator.Default.alloc<aws_socket>()
    private var closed = false
    val port: Int

    init {
        var initialized = false
        try {
            memScoped {
                val options = alloc<aws_socket_options>().apply {
                    type = aws_socket_type.AWS_SOCKET_STREAM
                    domain = aws_socket_domain.AWS_SOCKET_IPV4
                    impl_type = aws_socket_get_default_impl_type()
                }
                awsAssertOpSuccess(aws_socket_init(socket.ptr, Allocator.Default, options.ptr)) { "aws_socket_init()" }
                initialized = true

                val endpoint = alloc<aws_socket_endpoint>()
                "127.0.0.1".encodeToByteArray().forEachIndexed { i, b -> endpoint.address[i] = b }
                endpoint.address[9] = 0
                endpoint.port = 0u
                val bindOptions = alloc<aws_socket_bind_options>().apply { local_endpoint = endpoint.ptr }
                awsAssertOpSuccess(aws_socket_bind(socket.ptr, bindOptions.ptr)) { "aws_socket_bind()" }
                awsAssertOpSuccess(aws_socket_listen(socket.ptr, 1)) { "aws_socket_listen()" }

                val bound = alloc<aws_socket_endpoint>()
                awsAssertOpSuccess(aws_socket_get_bound_address(socket.ptr, bound.ptr)) { "aws_socket_get_bound_address()" }
                port = bound.port.toInt()
            }
        } catch (t: Throwable) {
            if (initialized) {
                aws_socket_close(socket.ptr)
                aws_socket_clean_up(socket.ptr)
            }
            Allocator.Default.free(socket.rawPtr)
            throw t
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        aws_socket_close(socket.ptr)
        aws_socket_clean_up(socket.ptr)
        Allocator.Default.free(socket.rawPtr)
    }
}
