package com.aether.app.codemode

import android.content.Context
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The WebView sandbox cannot be used on this device, or could not be started. The message is safe to show. */
class JsSandboxUnavailableException(message: String) : Exception(message)

private val directExecutor = Executor { it.run() }

/** Suspends until the future completes; cancelling the coroutine cancels the future. */
internal suspend fun <T> ListenableFuture<T>.awaitFuture(): T = suspendCancellableCoroutine { continuation ->
    addListener({
        try { val value = get(); if (continuation.isActive) continuation.resume(value) }
        catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e.cause ?: e) }
    }, directExecutor)
    continuation.invokeOnCancellation { cancel(true) }
}

/**
 * The only owner of the app's [JavaScriptSandbox]. androidx.javascriptengine 1.1.0 allows one
 * sandbox per application, so plugin hooks and Code Mode share this connection. It connects
 * lazily, and [reset] closes a dead or suspect connection so the next call reconnects.
 */
class JsSandboxProvider private constructor(context: Context) {
    internal val context: Context = context.applicationContext
    private val lock = Mutex()
    private var sandbox: JavaScriptSandbox? = null
    /** Set when the WebView lacks a required feature; the verdict cannot change within a process. */
    private var unsupportedReason: String? = null

    /** Why the sandbox cannot be used, or null when it connects and has every required feature. */
    suspend fun unavailableReason(): String? =
        try { connect(); null } catch (e: JsSandboxUnavailableException) { e.message }

    /** A fresh isolate with a heap cap. Throws [JsSandboxUnavailableException] when no sandbox can run. */
    suspend fun newIsolate(maxHeapBytes: Long): JavaScriptIsolate {
        val engine = connect()
        val params = IsolateStartupParameters().apply { setMaxHeapSizeBytes(maxHeapBytes) }
        return try { engine.createIsolate(params) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            reset()
            throw JsSandboxUnavailableException("JavaScript sandbox could not create an isolate: ${e.message}")
        }
    }

    /** Closes the shared connection (after a dead sandbox or a timeout); the next call reconnects. */
    suspend fun reset() {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { lock.withLock { closeLocked() } }
    }

    private fun closeLocked() {
        sandbox?.let { runCatching { it.close() } }
        sandbox = null
    }

    private suspend fun connect(): JavaScriptSandbox = lock.withLock {
        unsupportedReason?.let { throw JsSandboxUnavailableException(it) }
        sandbox?.let { return@withLock it }
        if (!JavaScriptSandbox.isSupported()) {
            throw JsSandboxUnavailableException("JavaScript needs a supported Android System WebView. Update WebView.")
        }
        val created = try { withTimeout(CONNECT_TIMEOUT_MS) { JavaScriptSandbox.createConnectedInstanceAsync(context).awaitFuture() } }
            catch (e: TimeoutCancellationException) { throw JsSandboxUnavailableException("The JavaScript sandbox could not start in time.") }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { throw JsSandboxUnavailableException("The JavaScript sandbox could not start: ${e.message}") }
        val missing = REQUIRED_FEATURES.filterNot { created.isFeatureSupported(it) }
        if (missing.isNotEmpty()) {
            runCatching { created.close() }
            val reason = "JavaScript needs a WebView with promise results, memory limits and termination. Update Android System WebView."
            unsupportedReason = reason
            throw JsSandboxUnavailableException(reason)
        }
        created.also { sandbox = it }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 5_000L
        private val REQUIRED_FEATURES = listOf(
            JavaScriptSandbox.JS_FEATURE_PROMISE_RETURN,
            JavaScriptSandbox.JS_FEATURE_ISOLATE_TERMINATION,
            JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE,
        )

        @Volatile private var shared: JsSandboxProvider? = null

        /** The process-wide provider, created on first use with the application context. */
        fun get(context: Context): JsSandboxProvider =
            shared ?: synchronized(this) { shared ?: JsSandboxProvider(context).also { shared = it } }

        /** The provider if any component has created it yet; Code Mode stays off until then. */
        fun existing(): JsSandboxProvider? = shared
    }
}
