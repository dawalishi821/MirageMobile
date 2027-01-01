package cn.mirage.steam

import `in`.dragonbra.javasteam.steam.cdn.Client
import `in`.dragonbra.javasteam.steam.cdn.DepotChunk
import `in`.dragonbra.javasteam.steam.cdn.Server
import `in`.dragonbra.javasteam.types.ChunkData
import `in`.dragonbra.javasteam.types.DepotManifest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.future
import okhttp3.Call
import okhttp3.EventListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier
import java.util.function.LongSupplier

/** One transfer on a potentially shared JavaSteam client. Each attempt owns only its own HTTP call. */
internal class CdnRequests @JvmOverloads constructor(
    private val client: Client,
    private val progress: WorkshopDownload.Progress,
    private val clock: LongSupplier = LongSupplier(System::nanoTime),
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean()
    private val active = ConcurrentHashMap.newKeySet<Attempt>()

    // JavaSteam's Future wrappers launch detached jobs. Use the suspend API and keep the
    // Call until body consumption finishes, including when the response headers arrived earlier.
    private class Attempt(val activity: WorkshopDownload.NetworkActivity) : EventListener() {
        @Volatile private var call: Call? = null
        @Volatile private var stopped = false

        override fun callStart(call: Call) {
            this.call = call
            if (stopped) call.cancel()
        }

        fun cancel() {
            stopped = true
            call?.cancel()
        }
    }

    companion object {
        private val current = ThreadLocal<Attempt>()

        @JvmStatic
        fun listenerFactory() = EventListener.Factory { current.get() ?: EventListener.NONE }

        // JavaSteam consumes ResponseBody.bytes() in the same coroutine as the request.
        @JvmStatic
        fun onBytesRead() {
            current.get()?.activity?.received()
        }
    }

    private fun <T> request(stopped: BooleanSupplier, block: suspend () -> T): T {
        WorkshopDownload.check(stopped)
        val attempt = Attempt(WorkshopDownload.NetworkActivity(progress, clock))
        active.add(attempt)
        try {
            check(!closed.get()) { "Download closed" }
            progress.activity()
            val future = scope.future(current.asContextElement(attempt)) { block() }
            try {
                return WorkshopDownload.waitFor(future, stopped, attempt.activity)
            } catch (error: Exception) {
                // A failed attempt may be followed by a bounded CDN cooldown. Count this
                // transition once, never the repeated polling while waiting for a response.
                if (!closed.get() && !stopped.asBoolean) progress.activity()
                throw error
            } finally {
                if (future.isCancelled) attempt.cancel()
            }
        } finally {
            active.remove(attempt)
        }
    }

    fun manifest(
        depot: Int,
        id: Long,
        code: Long,
        server: Server,
        key: ByteArray?,
        token: String?,
        stopped: BooleanSupplier,
    ): DepotManifest = request(stopped) {
        client.downloadManifest(depot, id, code.toULong(), server, key, null, token)
    }

    fun chunk(
        depot: Int,
        chunk: ChunkData,
        server: Server,
        destination: ByteArray,
        key: ByteArray?,
        token: String?,
        stopped: BooleanSupplier,
    ): Int = request(stopped) {
        // Mirror JavaSteam's downloadDepotChunkFuture buffer and decoder contract.
        val compressed = ByteArray(chunk.compressedLength)
        val size = client.downloadDepotChunk(depot, chunk, server, compressed, key, null, token)
        currentCoroutineContext().ensureActive()
        if (key != null) {
            DepotChunk.process(chunk, compressed, destination, key)
        } else {
            compressed.copyInto(destination, endIndex = size)
            size
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            active.forEach { it.cancel() }
            scope.cancel()
        }
    }
}
