package dev.nostos.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import dev.nostos.net.Problem
import dev.nostos.net.requireSafe
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class Route(val id: Int, val label: String)

internal const val MIC_ACCESS = "Microphone access"
internal const val MIC_BLOCKED = "Android silenced the microphone. Check microphone access in Quick Settings or close other recording apps, then try again."

interface Playback {
    fun enqueue(format: Pcm, bytes: ByteArray)
    suspend fun drain()
    fun interrupt(): Int
    val playedMs: Int
    val energy: Float get() = 0f
    fun isEcho(frame: ByteArray): Boolean = false
}
interface VoiceDevice {
    fun begin(onLoss: () -> Unit, routes: (List<Route>, Int?) -> Unit)
    fun select(id: Int): Boolean
    /** A system interruption ends this recording. Notify its owner on the main thread. */
    fun listen(scope: CoroutineScope, onBlocked: () -> Unit, onFrame: (ByteArray) -> Unit)
    fun silence()
    fun playback(scope: CoroutineScope, duplex: Boolean = false, firstFrame: () -> Unit): Playback
    fun release()
}

private fun speechAttributes() = AudioAttributes.Builder()
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build()

class AudioDevice(private val context: Context) : VoiceDevice {
    private val audio = requireNotNull(context.getSystemService(AudioManager::class.java))
    private var focus: AudioFocusRequest? = null
    private var oldMode: Int? = null
    private var routeCallback: AudioDeviceCallback? = null
    private var listener: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var micJob: Job? = null
    @Volatile private var activeRecorder: AudioRecord? = null
    private var playback: Track? = null
    private var currentRoute: Int? = null

    override fun begin(onLoss: () -> Unit, routes: (List<Route>, Int?) -> Unit) {
        requireSafe(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            "Microphone permission is required for voice.")
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(speechAttributes())
            .setOnAudioFocusChangeListener({ change ->
                if (change < 0) onLoss()
            }, Handler(Looper.getMainLooper())).build()
        requireSafe(audio.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED,
            "Another app has audio focus. End that session and try again.")
        focus = req
        oldMode = audio.mode
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        fun refresh() {
            val devices = audio.availableCommunicationDevices.mapNotNull {
                val label = when (it.type) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID -> "Bluetooth"
                    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "Headset"
                    else -> null
                }
                label?.let { name -> Route(it.id, name) }
            }
            currentRoute = audio.communicationDevice?.id
            routes(devices, currentRoute)
        }
        routeCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (removedDevices.any { it.id == currentRoute || it.isSink && it.type in setOf(
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
                        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET) }) onLoss()
                else refresh()
            }
        }.also { audio.registerAudioDeviceCallback(it, Handler(Looper.getMainLooper())) }
        listener = AudioManager.OnCommunicationDeviceChangedListener { refresh() }.also {
            audio.addOnCommunicationDeviceChangedListener(context.mainExecutor, it)
        }
        refresh()
    }

    override fun select(id: Int): Boolean {
        val target = audio.availableCommunicationDevices.firstOrNull { it.id == id } ?: return false
        return audio.setCommunicationDevice(target)
    }

    // Ensure recorder resources enter their finally block even for an immediate release.
    @OptIn(DelicateCoroutinesApi::class)
    @SuppressLint("MissingPermission")
    override fun listen(scope: CoroutineScope, onBlocked: () -> Unit, onFrame: (ByteArray) -> Unit) {
        if (micJob?.isActive == true) return
        requireSafe(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            "Microphone permission was revoked.")
        val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        requireSafe(minimum > 0, "This device cannot record mono 24 kHz PCM.")
        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
            .setBufferSizeInBytes(maxOf(minimum * 2, FRAME_SIZE * 8)).build()
        if (recorder.state != AudioRecord.STATE_INITIALIZED || recorder.sampleRate != RATE) {
            recorder.release()
            throw Problem("The microphone does not support 24 kHz PCM.")
        }
        activeRecorder = recorder
        val effects = listOfNotNull(
            runCatching { AcousticEchoCanceler.create(recorder.audioSessionId) }.getOrNull(),
            runCatching { NoiseSuppressor.create(recorder.audioSessionId) }.getOrNull()
        )
        effects.forEach { runCatching { it.enabled = true } }
        // Android can keep an AudioRecord running and feed it zeros while access is
        // blocked. Closing it prevents capture from resuming when access returns.
        val session = recorder.audioSessionId
        val monitor = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                if (activeRecorder !== recorder) return
                if (configs.any { it.clientAudioSessionId == session && it.isClientSilenced }) {
                    silence()
                    onBlocked()
                }
            }
        }
        fun dispose() {
            runCatching { recorder.unregisterAudioRecordingCallback(monitor) }
            effects.forEach { runCatching { it.release() } }
            runCatching { recorder.stop() }
            recorder.release()
        }
        try {
            recorder.registerAudioRecordingCallback(context.mainExecutor, monitor)
            recorder.startRecording()
            requireSafe(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING, "The microphone is busy or blocked.")
            if (recorder.activeRecordingConfiguration?.isClientSilenced == true) {
                throw Problem(MIC_BLOCKED, stage = MIC_ACCESS)
            }
        } catch (e: Exception) {
            activeRecorder = null
            dispose()
            throw e
        }
        micJob = scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            try {
                while (isActive && activeRecorder === recorder) {
                    val frame = ByteArray(FRAME_SIZE)
                    val n = recorder.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
                    if (!isActive || activeRecorder !== recorder) break
                    requireSafe(n == FRAME_SIZE, "Microphone disconnected.")
                    onFrame(frame)
                }
            } finally {
                dispose()
            }
        }
    }

    override fun silence() {
        val previous = activeRecorder
        activeRecorder = null
        micJob?.cancel()
        micJob = null
        runCatching { previous?.stop() }
    }
    override fun playback(scope: CoroutineScope, duplex: Boolean, firstFrame: () -> Unit): Playback {
        playback?.interrupt()
        val reference = if (duplex) SpeakerReference() else null
        return Track(scope, firstFrame, reference = reference).also { playback = it }
    }
    override fun release() {
        silence()
        playback?.interrupt()
        playback = null
        routeCallback?.let { runCatching { audio.unregisterAudioDeviceCallback(it) } }
        listener?.let { runCatching { audio.removeOnCommunicationDeviceChangedListener(it) } }
        routeCallback = null
        listener = null
        oldMode?.let {
            runCatching { audio.clearCommunicationDevice() }
            runCatching { audio.mode = it }
        }
        oldMode = null
        focus?.let { runCatching { audio.abandonAudioFocusRequest(it) } }
        focus = null
    }
}

/** The playback head, not bytes received or enqueued, determines truncation time. */
private class Track(scope: CoroutineScope, private val firstFrame: () -> Unit,
    private val attributes: AudioAttributes = speechAttributes(),
    private val reference: SpeakerReference? = null) : Playback {
    private val data = Channel<Pair<Pcm, ByteArray>>(65_536)
    private val meter = PlaybackEnergy()
    override val energy: Float get() = synchronized(lock) {
        meter.at(track?.playbackHeadPosition?.toLong() ?: 0L)
    }
    private val stopped = AtomicBoolean(false)
    private val byteCount = AtomicLong(0)
    private val lock = Any()
    private var track: AudioTrack? = null
    private var format: Pcm? = null
    private var elapsed = 0
    override val playedMs: Int get() = synchronized(lock) { if (stopped.get()) elapsed else measured() }
    override fun isEcho(frame: ByteArray) = !stopped.get() && reference?.matches(frame, playedMs) == true
    private fun measured(): Int {
        val rate = format?.rate ?: return elapsed
        val frames = track?.playbackHeadPosition ?: return elapsed
        return ((frames.toLong() and 0xffffffffL) * 1000 / rate).toInt()
    }

    private val worker = scope.async(Dispatchers.IO) {
        var written = 0L
        val onset = launch {
            while (isActive && playedMs == 0) delay(8)
            if (isActive && !stopped.get()) firstFrame()
        }
        try {
            var lastWrite = System.nanoTime()
            for ((pcm, bytes) in data) {
                lastWrite = System.nanoTime()
                val player = synchronized(lock) {
                    if (stopped.get()) throw CancellationException()
                    val audio = track ?: build(pcm).also {
                        track = it
                        format = pcm
                        // A short utterance need not fill the entire hardware buffer before it can play.
                        it.setStartThresholdInFrames(minOf(it.bufferCapacityInFrames, pcm.rate / 25))
                        it.play()
                    }
                    requireSafe(format == pcm, "Speech format changed during playback.")
                    audio
                }
                var offset = 0
                while (offset < bytes.size && isActive && !stopped.get()) {
                    val count = player.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    requireSafe(count >= 0, "Audio output disconnected.")
                    if (count > 0) reference?.append(pcm, bytes, offset, count)
                    offset += count
                    written += count
                    if (count > 0) lastWrite = System.nanoTime() else {
                        requireSafe(System.nanoTime() - lastWrite < 6_000_000_000L, "Audio output stalled. Playback stopped.")
                        delay(5)
                    }
                }
            }
            // Release even a final fragment shorter than our 40 ms startup cushion.
            synchronized(lock) {
                if (!stopped.get()) track?.setStartThresholdInFrames(1)
            }
            val drained = withTimeoutOrNull(6_000) {
                while (isActive && !stopped.get()) {
                    val remaining = synchronized(lock) {
                        val t = track ?: return@synchronized false
                        t.playbackHeadPosition.toLong() * requireNotNull(format).frameBytes < written
                    }
                    if (!remaining) break
                    delay(10)
                }
                true
            }
            requireSafe(drained == true && written > 0, "Audio output stalled. Playback stopped.")
            if (playedMs > 0) onset.join()
        } finally {
            onset.cancel()
            synchronized(lock) {
                // interrupt() already sampled the head before flush() reset the hardware cursor.
                if (!stopped.get()) elapsed = measured()
                runCatching { track?.pause() }
                runCatching { track?.flush() }
                track?.release()
                track = null
            }
        }
    }
    override fun enqueue(format: Pcm, bytes: ByteArray) {
        if (stopped.get()) return
        requireSafe(byteCount.addAndGet(bytes.size.toLong()) <= 18_000_000L &&
            bytes.size % format.frameBytes == 0, "Invalid or oversized audio stream.")
        meter.append(format, bytes)
        requireSafe(data.trySend(format to bytes).isSuccess, "Audio arrived after playback ended.")
    }
    override suspend fun drain() {
        data.close()
        worker.await()
    }
    override fun interrupt(): Int {
        synchronized(lock) {
            if (stopped.compareAndSet(false, true)) {
                elapsed = measured()
                runCatching { track?.pause() }
                runCatching { track?.flush() }
                data.cancel()
                worker.cancel()
            }
            return elapsed
        }
    }

    private fun build(pcm: Pcm): AudioTrack {
        val mask = if (pcm.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minimum = AudioTrack.getMinBufferSize(pcm.rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        requireSafe(minimum > 0, "Unsupported output format.")
        return AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(pcm.rate).setChannelMask(mask).build())
            .setBufferSizeInBytes(maxOf(minimum, pcm.rate * pcm.frameBytes / 8))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
    }
}

/** Play a short user-requested speech preview without opening the microphone or changing the call route. */
suspend fun playSample(context: Context, produce: suspend ((Pcm, ByteArray) -> Unit) -> Unit) = coroutineScope {
    val manager = requireNotNull(context.getSystemService(AudioManager::class.java))
    val attrs = AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .setUsage(AudioAttributes.USAGE_MEDIA).build()
    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attrs)
        .setOnAudioFocusChangeListener({ if (it < 0) cancel() }, Handler(Looper.getMainLooper())).build()
    requireSafe(manager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED, "Audio focus unavailable.")
    val player = Track(this, {}, attrs)
    try {
        produce(player::enqueue)
        player.drain()
    } finally {
        player.interrupt()
        manager.abandonAudioFocusRequest(req)
    }
}
