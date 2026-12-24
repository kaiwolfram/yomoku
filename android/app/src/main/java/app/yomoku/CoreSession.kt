package app.yomoku

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.yomoku.nativebridge.BackupError
import app.yomoku.nativebridge.BackupListener
import app.yomoku.nativebridge.DictionaryProvider
import app.yomoku.nativebridge.EffectsListener
import app.yomoku.nativebridge.FfiError
import app.yomoku.nativebridge.NativeBridge
import app.yomoku.shared.AnkiExportError
import app.yomoku.shared.AnkiExportPhase
import app.yomoku.shared.AnkiLiveOperation
import app.yomoku.shared.AnkiLiveResult
import app.yomoku.shared.AnkiPreflightOperation
import app.yomoku.shared.AnkiPreflightResult
import app.yomoku.shared.AnkiSetupPhase
import app.yomoku.shared.ContentRoute
import app.yomoku.shared.Event
import app.yomoku.shared.FeedbackStatus
import app.yomoku.shared.Requests
import app.yomoku.shared.ShellEffect
import app.yomoku.shared.ViewModel
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

internal enum class CoreRenderSource {
    DISPATCH,
    CALLBACK,
    REPLAY,
}

/** Main-thread render phases; publication includes structural equality and state notification. */
internal data class CoreRenderMeasurement(
    val source: CoreRenderSource,
    val nativeViewNanos: Long,
    val decodeNanos: Long,
    val publishNanos: Long,
    val payloadBytes: Int,
    val loadedRows: Int,
    val published: Boolean,
)

/** Callback native work/queue delay and subsequent renders are outside these intervals. */
internal data class CoreRequestsMeasurement(
    val source: CoreRenderSource,
    val eventEncodeNanos: Long?,
    val nativeUpdateNanos: Long?,
    val requestDecodeNanos: Long,
    val payloadBytes: Int,
    val requestCount: Int,
)

/** Arrival at Kotlin excludes preceding native work; handling includes render/observer work. */
internal data class CoreCallbackMeasurement(
    val arrivedNanos: Long,
    val queueNanos: Long,
    val handleNanos: Long,
    val payloadBytes: Int,
)

/** Owns a native handle and a render snapshot; application state stays in Rust. */
internal class CoreSession(
    databasePath: String,
    dictionary: DictionaryProvider,
    private val cancellationExecutor: ExecutorService = Executors.newSingleThreadExecutor(),
    private val ankiExecutor: ExecutorService = Executors.newSingleThreadExecutor(),
    private val readAnkiPreflight: (AnkiPreflightOperation) -> AnkiPreflightResult = {
        AnkiPreflightResult.Failed(AnkiExportError.PROVIDERUNAVAILABLE)
    },
    private val invokeAnkiLive: (AnkiLiveOperation) -> AnkiLiveResult = {
        AnkiLiveResult.NoSubmission
    },
    private val needsAnkiPermission: () -> Boolean = { false },
    readAnkiDecks: () -> AnkiReadResult<List<AnkiProviderDeck>> = {
        AnkiReadResult.Failed(AnkiReadError.ProviderUnavailable)
    },
    resolveAnkiNotes: (List<AnkiProviderNoteId>) -> AnkiReadResult<Intent?> = {
        AnkiReadResult.Failed(AnkiReadError.ProviderUnavailable)
    },
    resolveAnkiNote: (AnkiProviderNoteId) -> AnkiReadResult<Intent?> = {
        AnkiReadResult.Failed(AnkiReadError.ProviderUnavailable)
    },
) : AutoCloseable {
    // Retained with this handle across Activity recreation; never restored into a new handle.
    val sessionKey: String = UUID.randomUUID().toString()
    private val mainHandler = Handler(Looper.getMainLooper())
    var isClosed = false
        private set

    private var closing = false
    private var backupInProgress = false
    private var cancellationPending = false
    private var closeRetryScheduled = false
    private var scheduledAnkiPreparation: ULong? = null
    private var checkedAnkiDeck: Long? = null
    private var ankiSetupScheduled = false
    var onClosed: (() -> Unit)? = null
    private val closeRetry = Runnable {
        closeRetryScheduled = false
        if (closing) {
            if (!view.storageBusy) {
                when {
                    view.completionSavePending -> send(Event.RetryReaderCompletion)
                }
            }
        }
        finishClosing()
    }

    init {
        requireMainThread()
    }

    private val bridge =
        NativeBridge(
            databasePath,
            object : EffectsListener {
                override fun onEffects(requests: ByteArray) {
                    val observer = onCallbackMeasured
                    val arrived = if (observer != null) System.nanoTime() else 0L
                    mainHandler.post {
                        if (!isClosed) {
                            val start = if (observer != null) System.nanoTime() else 0L
                            render(requests, fromCallback = true)
                            finishClosing()
                            if (observer != null && onCallbackMeasured === observer) {
                                val end = System.nanoTime()
                                observer(
                                    CoreCallbackMeasurement(
                                        arrived,
                                        start - arrived,
                                        end - start,
                                        requests.size,
                                    )
                                )
                            }
                        }
                    }
                }

                override fun onError(error: FfiError) {
                    mainHandler.post { if (!isClosed) throw error }
                }
            },
            dictionary,
        )

    private val ankiLiveWorker =
        AnkiLiveWorker(
            ankiExecutor,
            invokeAnkiLive,
            { mainHandler.post(it) },
        ) { id, result ->
            if (!closing && !isClosed) {
                render(bridge.resolve(id, result.bincodeSerialize()))
                finishClosing()
            }
        }

    var view: ViewModel by mutableStateOf(ViewModel.bincodeDeserialize(bridge.view()))
        private set

    val ankiDecks = AnkiDeckDiscovery(ankiExecutor, readAnkiDecks)
    val ankiBrowser =
        AnkiNoteBrowser(ankiExecutor, resolveAnkiNote, { view.ankiEntries }, resolveAnkiNotes) {
            view.ankiExport?.takeIf {
                view.settingsOpen ||
                    (view.contentRoute == ContentRoute.READER &&
                        view.effectiveReaderWord?.selection != null)
            }
        }

    private var ankiPermissionPending = false

    val canStartBackup: Boolean
        get() =
            !closing &&
                !backupInProgress &&
                view.settingsOpen &&
                !view.feedbackOpen &&
                !view.backupStorageBusy &&
                !ankiPermissionPending &&
                view.ankiExport == null &&
                view.ankiSetup != AnkiSetupPhase.Checking &&
                ankiDecks.state !is AnkiDeckDiscoveryState.Loading

    fun beginBackup(): Boolean {
        requireMainThread()
        if (!canStartBackup) return false
        backupInProgress = true
        return true
    }

    suspend fun runBackup(operation: BackupOperation, path: String) {
        requireMainThread()
        check(backupInProgress && !closing)
        suspendCoroutine<Unit> { continuation ->
            val listener =
                object : BackupListener {
                    override fun onComplete() = continuation.resume(Unit)

                    override fun onError(error: BackupError) =
                        continuation.resumeWithException(error)
                }
            when (operation) {
                BackupOperation.Export -> bridge.createBackupSnapshot(path, listener)
                BackupOperation.Import -> bridge.restoreBackupSnapshot(path, listener)
            }
        }
    }

    fun endBackup() {
        requireMainThread()
        backupInProgress = false
        finishClosing()
        if (!closing) scheduleAnkiSetup()
    }

    fun configureAnki(requestPermission: () -> Unit) {
        requireMainThread()
        if (
            closing ||
                backupInProgress ||
                isClosed ||
                !view.settingsOpen ||
                ankiPermissionPending ||
                ankiDecks.state is AnkiDeckDiscoveryState.Loading ||
                view.ankiSettings.phase != app.yomoku.shared.AnkiSettingsPhase.READY ||
                view.ankiExport != null
        )
            return
        if (needsAnkiPermission()) {
            ankiPermissionPending = true
            requestPermission()
        } else checkAnkiDecks()
    }

    fun ankiPermissionResult(granted: Boolean) {
        requireMainThread()
        if (!ankiPermissionPending || closing || isClosed) return
        ankiPermissionPending = false
        if (granted) checkAnkiDecks() else ankiDecks.permissionDenied()
    }

    fun checkAnkiDecks() {
        requireMainThread()
        if (!closing && !backupInProgress && !isClosed && view.settingsOpen) {
            if (ankiDecks.state is AnkiDeckDiscoveryState.Loading) return
            ankiDecks.check()
            checkedAnkiDeck = view.ankiSettings.defaultDeckId
            send(Event.CheckAnkiSetup(app.yomoku.shared.AnkiSetupRequest.CONFIGURE))
        }
    }

    fun refreshAnkiSetup() {
        requireMainThread()
        if (!closing && !isClosed) {
            checkedAnkiDeck = null
            scheduleAnkiSetup()
        }
    }

    private fun scheduleAnkiSetup() {
        val deck = view.ankiSettings.defaultDeckId
        if (deck == null) {
            checkedAnkiDeck = null
            return
        }
        if (
            closing ||
                backupInProgress ||
                view.ankiExport != null ||
                ankiSetupScheduled ||
                deck == checkedAnkiDeck ||
                view.ankiSettings.phase != app.yomoku.shared.AnkiSettingsPhase.READY
        )
            return
        ankiSetupScheduled = true
        mainHandler.post {
            ankiSetupScheduled = false
            if (
                !closing &&
                    !backupInProgress &&
                    !isClosed &&
                    view.ankiSettings.defaultDeckId == deck &&
                    view.ankiExport == null
            ) {
                checkedAnkiDeck = deck
                send(Event.CheckAnkiSetup(app.yomoku.shared.AnkiSetupRequest.REFRESH))
            }
        }
    }

    // Platform import sequencing observes committed core outcomes, on the main thread.
    var onViewChanged: (() -> Unit)? = null

    // Opt-in diagnostics only. Normal renders read no clocks and retain no samples.
    var onRenderMeasured: ((CoreRenderMeasurement) -> Unit)? = null
        set(value) {
            requireMainThread()
            field = value
        }

    var onRequestsMeasured: ((CoreRequestsMeasurement) -> Unit)? = null
        set(value) {
            requireMainThread()
            field = value
        }

    // Read on the native worker at arrival; install/remove and delivery stay on the main thread.
    @Volatile
    var onCallbackMeasured: ((CoreCallbackMeasurement) -> Unit)? = null
        set(value) {
            requireMainThread()
            field = value
        }

    /**
     * Re-read the current native snapshot through the production publication path, diagnostics
     * only.
     */
    fun measureCurrentView() {
        requireMainThread()
        check(!closing && onRenderMeasured != null)
        renderView(CoreRenderSource.REPLAY)
    }

    val images =
        EpubImageLoader(
            read = { key, listener ->
                bridge.loadEpubImageAsset(
                    key.documentId,
                    key.asset.path,
                    key.asset.mediaType,
                    listener,
                )
            }
        )

    val covers = EpubCoverLoader(bridge::loadEpubCoverReference, images)

    init {
        dispatch(Event.RefreshLibrary)
        dispatch(Event.LoadAnkiSettings)
        dispatch(Event.LoadStatisticsPreferences)
    }

    fun dispatch(event: Event) {
        requireMainThread()
        if (backupInProgress) return
        // Compose can dispose its transient selection after ViewModel teardown begins.
        if (closing && event == Event.DismissReaderWord) return
        check(!closing) { "CoreSession is closing or closed" }
        send(event)
        finishClosing()
    }

    fun acceptsFileImport(session: String): Boolean {
        requireMainThread()
        return !closing && !backupInProgress && session == sessionKey
    }

    /** The import worker has encoded the typed event. Submit on main with other events. */
    fun dispatchEncodedImport(bytes: ByteArray, encodeNanos: Long?) {
        requireMainThread()
        check(!closing && !backupInProgress && !view.storageBusy)
        sendEncoded(bytes, encodeNanos)
        finishClosing()
    }

    fun setForeground(foreground: Boolean) {
        requireMainThread()
        check(!closing) { "CoreSession is closing or closed" }
        bridge.setForeground(foreground)
    }

    /** The native commit gate may wait. Keep the handle alive until this direct call returns. */
    fun cancelFileImport(onComplete: () -> Unit) {
        requireMainThread()
        check(!closing && !cancellationPending)
        cancellationPending = true
        cancellationExecutor.execute {
            val result = runCatching { bridge.cancelFileImport() }
            mainHandler.post {
                cancellationPending = false
                try {
                    result.getOrThrow()
                    onComplete()
                } finally {
                    finishClosing()
                }
            }
        }
    }

    private fun send(event: Event) {
        if (onRequestsMeasured == null) {
            render(bridge.update(event.bincodeSerialize()))
            return
        }
        val start = System.nanoTime()
        val bytes = event.bincodeSerialize()
        sendEncoded(bytes, System.nanoTime() - start)
    }

    private fun sendEncoded(bytes: ByteArray, encodeNanos: Long?) {
        if (onRequestsMeasured == null) {
            render(bridge.update(bytes))
            return
        }
        val start = System.nanoTime()
        val requests = bridge.update(bytes)
        render(
            requests,
            eventEncodeNanos = encodeNanos,
            nativeUpdateNanos = System.nanoTime() - start,
        )
    }

    private fun finishClosing() {
        if (closing && !view.statistics.savingPreferences) {
            if (
                !view.storageBusy &&
                    !view.completionSavePending &&
                    !cancellationPending &&
                    !backupInProgress &&
                    view.feedbackStatus != FeedbackStatus.SENDING
            ) {
                cancelCloseRetry()
                isClosed = true
                bridge.close()
                cancellationExecutor.shutdown()
                ankiExecutor.shutdown()
                onClosed?.invoke()
            } else if (
                !view.storageBusy &&
                    !backupInProgress &&
                    view.feedbackStatus != FeedbackStatus.SENDING
            ) {
                // onCleared has no UI left for Retry. Keep the exact core obligation alive.
                scheduleCloseRetry(1_000L)
            }
            return
        }
    }

    private fun scheduleCloseRetry(delayMs: Long) {
        if (!closeRetryScheduled) {
            closeRetryScheduled = true
            mainHandler.postDelayed(closeRetry, delayMs)
        }
    }

    private fun cancelCloseRetry() {
        mainHandler.removeCallbacks(closeRetry)
        closeRetryScheduled = false
    }

    private fun render(
        requests: ByteArray,
        fromCallback: Boolean = false,
        eventEncodeNanos: Long? = null,
        nativeUpdateNanos: Long? = null,
    ) {
        val observer = onRequestsMeasured
        val start = if (observer != null) System.nanoTime() else 0L
        val decoded = Requests.bincodeDeserialize(requests).value
        val decodeNanos = if (observer != null) System.nanoTime() - start else 0L
        val source = if (fromCallback) CoreRenderSource.CALLBACK else CoreRenderSource.DISPATCH
        for (request in decoded) {
            when (request.effect) {
                is ShellEffect.Render -> renderView(source)

                is ShellEffect.AnkiLive -> {
                    val operation = request.effect.value
                    ankiLiveWorker.dispatch(request.id, operation)
                }
                is ShellEffect.AnkiExportPreflight -> {
                    val operation = request.effect.value
                    readAnki(request.id, { readAnkiPreflight(operation).bincodeSerialize() }) {
                        AnkiPreflightResult.Failed(AnkiExportError.PROVIDERFAILURE)
                            .bincodeSerialize()
                    }
                }
            }
        }
        onViewChanged?.invoke()
        observer?.invoke(
            CoreRequestsMeasurement(
                source,
                eventEncodeNanos,
                nativeUpdateNanos,
                decodeNanos,
                requests.size,
                decoded.size,
            )
        )
        dispatchReadyAnki()
        ankiBrowser.refresh()
        scheduleAnkiSetup()
    }

    /** Only an active native owner can expose Ready; dispatch consumes its permit. */
    private fun dispatchReadyAnki() {
        val export = view.ankiExport ?: return
        if (
            closing ||
                backupInProgress ||
                export.phase != AnkiExportPhase.Ready ||
                scheduledAnkiPreparation == export.preparationId
        )
            return
        scheduledAnkiPreparation = export.preparationId
        // Leave the render/observer stack before consuming the permit. Recheck the retained
        // owner on delivery so close or an intervening state change cannot launch queued work.
        mainHandler.post {
            if (
                !closing &&
                    !backupInProgress &&
                    !isClosed &&
                    view.ankiExport?.preparationId == export.preparationId &&
                    view.ankiExport?.phase == AnkiExportPhase.Ready
            ) {
                send(Event.DispatchAnkiLive)
                finishClosing()
            }
        }
    }

    /** Both read protocols share worker/main delivery and the retained handle's close gate. */
    private fun readAnki(id: UInt, read: () -> ByteArray, failed: () -> ByteArray) {
        if (closing) return
        ankiExecutor.execute {
            val result =
                try {
                    read()
                } catch (_: Exception) {
                    failed()
                }
            mainHandler.post {
                // Read callbacks never keep a closing handle alive or reach a restarted bridge.
                if (!closing && !isClosed) {
                    render(bridge.resolve(id, result))
                    finishClosing()
                }
            }
        }
    }

    private fun renderView(source: CoreRenderSource) {
        val observer = onRenderMeasured
        if (observer == null) {
            view = ViewModel.bincodeDeserialize(bridge.view())
            return
        }
        val start = System.nanoTime()
        val bytes = bridge.view()
        val retrieved = System.nanoTime()
        val decoded = ViewModel.bincodeDeserialize(bytes)
        val deserialized = System.nanoTime()
        view = decoded
        val published = System.nanoTime()
        observer(
            CoreRenderMeasurement(
                source,
                retrieved - start,
                deserialized - retrieved,
                published - deserialized,
                bytes.size,
                decoded.vocabulary.rows.size,
                view === decoded,
            )
        )
    }

    override fun close() {
        requireMainThread()
        if (!closing) {
            covers.close()
            images.close()
            closing = true
            ankiDecks.close()
            ankiBrowser.close()
            ankiLiveWorker.close()
            finishClosing()
        }
    }

    private fun requireMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "CoreSession requires the main thread"
        }
    }
}
