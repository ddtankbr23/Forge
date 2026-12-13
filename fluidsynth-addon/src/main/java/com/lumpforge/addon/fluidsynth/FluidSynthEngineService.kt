package com.lumpforge.addon.fluidsynth

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import dev.kotlinds.fluidsynthkmp.MidiFilePlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream

private object FluidSynthProtocol {
    const val CMD_PLAY = 1
    const val CMD_PAUSE = 2
    const val CMD_RESUME = 3
    const val CMD_STOP = 4
    const val CMD_PING = 5
    const val EVENT_STARTED = 101
    const val EVENT_PAUSED = 102
    const val EVENT_STOPPED = 103
    const val EVENT_COMPLETED = 104
    const val EVENT_PROGRESS = 106
    const val EVENT_PONG = 107
    const val EVENT_ERROR = 199
    const val KEY_MIDI_FD = "audioengine.midi.fd"
    const val KEY_SF2_FD = "audioengine.sf2.fd"
    const val KEY_MESSAGE = "audioengine.message"
}

private data class PlayDescriptors(
    val midi: ParcelFileDescriptor,
    val soundFont: ParcelFileDescriptor
)

class FluidSynthEngineService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operationMutex = Mutex()
    @Volatile private var activePlayer: MidiFilePlayer? = null
    @Volatile private var activeMidiFile: File? = null
    @Volatile private var activeSoundFontFile: File? = null
    @Volatile private var playbackPaused = false
    private var completionMonitor: Job? = null

    companion object {
        private const val TAG = "LumpForgeFluidSynth"
    }

    private val incomingMessenger by lazy {
        Messenger(Handler(Looper.getMainLooper()) { message ->
            // Message objects are recycled by Android as soon as this Handler returns.
            // Snapshot every field needed by background work before returning.
            val command = message.what
            val replyTo = message.replyTo
            val senderUid = message.sendingUid
            Log.i(TAG, "Messenger received what=$command, uid=$senderUid, replyTo=${replyTo != null}")

            val trusted = runCatching { isTrustedClient(senderUid) }
                .getOrElse { error ->
                    Log.e(TAG, "Could not validate client signature", error)
                    false
                }
            if (!trusted) {
                val detail = "Access denied: UID=$senderUid; client signing certificate does not match FluidSynth."
                Log.e(TAG, detail)
                sendEvent(replyTo, FluidSynthProtocol.EVENT_ERROR, detail)
                return@Handler true
            }

            when (command) {
                FluidSynthProtocol.CMD_PING -> {
                    val detail = "Messenger channel confirmed. Client UID=$senderUid; signature matched."
                    Log.i(TAG, detail)
                    sendEvent(replyTo, FluidSynthProtocol.EVENT_PONG, detail)
                }
                FluidSynthProtocol.CMD_PLAY -> {
                    // Unparcel file descriptors while the incoming Message is still valid.
                    val descriptors = try {
                        readPlayDescriptors(message)
                    } catch (error: Exception) {
                        val detail = "Could not extract files from PLAY message: ${error.localizedMessage ?: error.javaClass.simpleName}."
                        Log.e(TAG, detail, error)
                        sendEvent(replyTo, FluidSynthProtocol.EVENT_ERROR, detail)
                        return@Handler true
                    }

                    sendEvent(
                        replyTo,
                        FluidSynthProtocol.EVENT_PROGRESS,
                        "IPC confirmed. FluidSynth received PLAY and both file descriptors."
                    )

                    val midiDescriptor = descriptors.midi
                    val soundFontDescriptor = descriptors.soundFont
                    serviceScope.launch {
                        handlePlay(midiDescriptor, soundFontDescriptor, replyTo)
                    }
                }
                FluidSynthProtocol.CMD_PAUSE -> {
                    serviceScope.launch { handlePause(replyTo) }
                }
                FluidSynthProtocol.CMD_RESUME -> {
                    serviceScope.launch { handleResume(replyTo) }
                }
                FluidSynthProtocol.CMD_STOP -> {
                    serviceScope.launch { handleStop(replyTo) }
                }
                else -> {
                    sendEvent(
                        replyTo,
                        FluidSynthProtocol.EVENT_ERROR,
                        "FluidSynth received an unknown command: $command."
                    )
                }
            }
            true
        })
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.i(TAG, "Bound by LumpForge; creating the headless audio engine.")
        return incomingMessenger.binder
    }

    private fun readPlayDescriptors(message: Message): PlayDescriptors {
        var midiDescriptor: ParcelFileDescriptor? = null
        var soundFontDescriptor: ParcelFileDescriptor? = null
        try {
            val bundle = message.data.apply {
                classLoader = ParcelFileDescriptor::class.java.classLoader
            }
            @Suppress("DEPRECATION")
            midiDescriptor = bundle.getParcelable<ParcelFileDescriptor>(FluidSynthProtocol.KEY_MIDI_FD)
            @Suppress("DEPRECATION")
            soundFontDescriptor = bundle.getParcelable<ParcelFileDescriptor>(FluidSynthProtocol.KEY_SF2_FD)

            require(midiDescriptor != null) {
                "LumpForge did not send the MIDI file descriptor."
            }
            require(soundFontDescriptor != null) {
                "LumpForge did not send the SoundFont .sf2 descriptor."
            }
            return PlayDescriptors(requireNotNull(midiDescriptor), requireNotNull(soundFontDescriptor))
        } catch (error: Exception) {
            runCatching { midiDescriptor?.close() }
            runCatching { soundFontDescriptor?.close() }
            throw error
        }
    }

    private fun isTrustedClient(sendingUid: Int): Boolean {
        if (sendingUid < 0) return false
        return packageManager.checkSignatures(
            Process.myUid(),
            sendingUid
        ) == PackageManager.SIGNATURE_MATCH
    }

    private suspend fun handlePlay(
        midiDescriptor: ParcelFileDescriptor,
        soundFontDescriptor: ParcelFileDescriptor,
        replyTo: Messenger?
    ) {
        if (replyTo == null) {
            runCatching { midiDescriptor.close() }
            runCatching { soundFontDescriptor.close() }
            return
        }
        var stage = "preparing the captured Messenger file descriptors"
        try {
            stage = "waiting for the audio engine initialization slot"
            sendProgress(replyTo, "Files received. Preparing the companion's private storage.")
            val player = operationMutex.withLock {
                completionMonitor?.cancel()
                completionMonitor = null
                releaseCurrentLocked()
                val midiFile = File(cacheDir, "lumpforge-input.mid")
                val soundFontFile = File(cacheDir, "lumpforge-input.sf2")
                activeMidiFile = midiFile
                activeSoundFontFile = soundFontFile

                stage = "copying the MIDI file"
                sendProgress(replyTo, "Copying MIDI track to private storage.")
                copyDescriptor(midiDescriptor, midiFile)
                require(midiFile.length() >= 14L) { "The received MIDI file is incomplete." }

                stage = "copying the SoundFont"
                sendProgress(replyTo, "Copying SoundFont .sf2 to private storage.")
                copyDescriptor(soundFontDescriptor, soundFontFile)
                require(soundFontFile.length() >= 12L) { "The received SoundFont file is incomplete." }

                val midiKb = midiFile.length() / 1024.0
                val sf2Mb = soundFontFile.length() / (1024.0 * 1024.0)
                stage = "initializing FluidSynth, opening audio output, and loading MIDI/SoundFont"
                sendProgress(
                    replyTo,
                    String.format(
                        java.util.Locale.ROOT,
                        "Files copied (MIDI %.1f KB; SoundFont %.1f MB). Initializing synthesizer, audio output, and MIDI sequence.",
                        midiKb,
                        sf2Mb
                    )
                )

                val createdPlayer = MidiFilePlayer(
                    soundFontFile.absolutePath,
                    midiFile.absolutePath,
                    44_100
                )
                activePlayer = createdPlayer
                playbackPaused = false

                stage = "starting native MIDI playback"
                sendProgress(replyTo, "Engine initialized. Sending MIDI playback command.")
                createdPlayer.play()
                createdPlayer
            }
            startCompletionMonitor(player, replyTo)
            sendEvent(replyTo, FluidSynthProtocol.EVENT_STARTED)
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            runCatching {
                operationMutex.withLock {
                    completionMonitor?.cancel()
                    completionMonitor = null
                    releaseCurrentLocked()
                }
            }
            sendEvent(
                replyTo,
                FluidSynthProtocol.EVENT_ERROR,
                "Failed at stage «$stage»: ${error.localizedMessage ?: error.javaClass.simpleName}."
            )
        } finally {
            runCatching { midiDescriptor.close() }
            runCatching { soundFontDescriptor.close() }
        }
    }

    private suspend fun handlePause(replyTo: Messenger?) {
        try {
            operationMutex.withLock {
                val player = activePlayer
                    ?: throw IllegalStateException("No FluidSynth track is loaded.")
                player.pause()
                playbackPaused = true
            }
            sendEvent(replyTo, FluidSynthProtocol.EVENT_PAUSED)
        } catch (error: Exception) {
            sendEvent(replyTo, FluidSynthProtocol.EVENT_ERROR, error.localizedMessage)
        }
    }

    private suspend fun handleResume(replyTo: Messenger?) {
        try {
            operationMutex.withLock {
                val player = activePlayer
                    ?: throw IllegalStateException("No FluidSynth track is loaded.")
                player.play()
                playbackPaused = false
            }
            sendEvent(replyTo, FluidSynthProtocol.EVENT_STARTED)
        } catch (error: Exception) {
            sendEvent(replyTo, FluidSynthProtocol.EVENT_ERROR, error.localizedMessage)
        }
    }

    private suspend fun handleStop(replyTo: Messenger?) {
        operationMutex.withLock {
            completionMonitor?.cancel()
            completionMonitor = null
            releaseCurrentLocked()
        }
        sendEvent(replyTo, FluidSynthProtocol.EVENT_STOPPED)
    }

    private fun startCompletionMonitor(player: MidiFilePlayer, replyTo: Messenger) {
        completionMonitor?.cancel()
        completionMonitor = serviceScope.launch {
            delay(250)
            while (isActive) {
                val state = operationMutex.withLock {
                    when {
                        activePlayer !== player -> 0
                        playbackPaused -> 1
                        !player.isPlaying -> 2
                        else -> 1
                    }
                }
                if (state == 0) break
                if (state == 2) {
                    val completed = operationMutex.withLock {
                        if (activePlayer === player && !playbackPaused && !player.isPlaying) {
                            releaseCurrentLocked()
                            true
                        } else {
                            false
                        }
                    }
                    if (completed) {
                        sendEvent(replyTo, FluidSynthProtocol.EVENT_COMPLETED)
                        break
                    }
                }
                delay(180)
            }
        }
    }

    private fun copyDescriptor(descriptor: ParcelFileDescriptor, target: File) {
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output, 64 * 1024)
                output.fd.sync()
            }
        }
    }

    private fun releaseCurrentLocked() {
        val player = activePlayer
        activePlayer = null
        if (player != null) {
            runCatching { player.stop() }
            runCatching { player.close() }
        }
        activeMidiFile?.delete()
        activeMidiFile = null
        activeSoundFontFile?.delete()
        activeSoundFontFile = null
        playbackPaused = false
    }

    private fun sendProgress(target: Messenger?, detail: String) {
        sendEvent(target, FluidSynthProtocol.EVENT_PROGRESS, detail)
    }

    private fun sendEvent(target: Messenger?, event: Int, detail: String? = null) {
        if (target == null) {
            Log.e(TAG, "Cannot reply because replyTo is null (event=$event).")
            return
        }
        runCatching {
            val reply = Message.obtain(null, event)
            if (detail != null) reply.data = Bundle().apply {
                putString(FluidSynthProtocol.KEY_MESSAGE, detail)
            }
            target.send(reply)
            Log.i(TAG, "Sent event=$event: ${detail ?: "(no detail)"}")
        }.onFailure { error ->
            Log.e(TAG, "Failed to send event $event to LumpForge", error)
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "Last client unbound; stopping FluidSynth and releasing native resources.")
        completionMonitor?.cancel()
        completionMonitor = null
        serviceScope.cancel()
        runCatching {
            activePlayer?.let { player ->
                runCatching { player.stop() }
                runCatching { player.close() }
            }
            activePlayer = null
            activeMidiFile?.delete()
            activeMidiFile = null
            activeSoundFontFile?.delete()
            activeSoundFontFile = null
            playbackPaused = false
        }
        super.onDestroy()
    }
}
