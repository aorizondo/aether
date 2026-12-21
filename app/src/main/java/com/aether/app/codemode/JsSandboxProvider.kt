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
 * lazily, and [release] closes a dead connection so the next call reconnects.
 */
class JsSandboxProvider private constructor(context: Context) {
    internal val context: Context = context.applicationContext
    private val lock = Mutex()
    private var sandbox: JavaScriptSandbox? = null
    private val owners = java.util.WeakHashMap<JavaScriptIsolate, JavaScriptSandbox>()
    /** Set when the WebView lacks a required feature; the verdict cannot change within a process. */
    @Volatile private var unsupportedReason: String? = null

    /** True when the device lacks WebView support or a required feature; connection hiccups do not set it. */
    val isPermanentlyUnavailable: Boolean get() = unsupportedReason != null

    /** Why the sandbox cannot be used, or null when it connects and has every required feature. */
    suspend fun unavailableReason(): String? =
        try { connect(); null } catch (e: JsSandboxUnavailableException) { e.message }

    /** A fresh isolate with a heap cap. Throws [JsSandboxUnavailableException] when no sandbox can run. */
    suspend fun newIsolate(maxHeapBytes: Long): JavaScriptIsolate {
        val engine = connect()
        val params = IsolateStartupParameters().apply {
            setMaxHeapSizeBytes(maxHeapBytes)
            if (engine.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT)) {
                setMaxEvaluationReturnSizeBytes(MAX_RETURN_BYTES)
            }
        }
        return try { engine.createIsolate(params).also { synchronized(owners) { owners[it] = engine } } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            // Only the sandbox this attempt used is suspect; a newer healthy one stays.
            reset(engine)
            throw JsSandboxUnavailableException("JavaScript sandbox could not create an isolate: ${e.message}")
        }
    }

    /**
     * Closes [isolate]. When [error] says the whole sandbox died or ran out of memory, also closes the
     * sandbox that isolate belonged to, so the next call reconnects. Ordinary JavaScript errors, timeouts
     * and cancellations close only the isolate: the sandbox is shared with every other JavaScript user.
     */
    suspend fun release(isolate: JavaScriptIsolate, error: Throwable? = null) {
        val owner = synchronized(owners) { owners.remove(isolate) }
        runCatching { isolate.close() }
        if (owner != null && isSandboxFatal(error)) reset(owner)
    }

    /** Closes [expected] if it is still the current sandbox; the next call reconnects. A newer sandbox is left alone. */
    suspend fun reset(expected: JavaScriptSandbox) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            lock.withLock {
                if (sandbox === expected) closeLocked() else runCatching { expected.close() }
            }
        }
    }

    private fun closeLocked() {
        sandbox?.let { runCatching { it.close() } }
        sandbox = null
    }

    private suspend fun connect(): JavaScriptSandbox = lock.withLock {
        unsupportedReason?.let { throw JsSandboxUnavailableException(it) }
        sandbox?.let { return@withLock it }
        if (!JavaScriptSandbox.isSupported()) {
            unsupportedReason = "JavaScript needs a supported Android System WebView. Update WebView."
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
        /** Cap on one evaluation's result when the engine lifts the Binder limit. */
        private const val MAX_RETURN_BYTES = 256 * 1024

        /** True for the failures that mean the sandbox process is gone or unusable. */
        internal fun isSandboxFatal(error: Throwable?): Boolean =
            error is androidx.javascriptengine.SandboxDeadException || error is androidx.javascriptengine.MemoryLimitExceededException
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
