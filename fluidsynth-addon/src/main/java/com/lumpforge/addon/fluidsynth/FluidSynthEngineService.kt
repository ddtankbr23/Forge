package com.lumpforge.addon.fluidsynth

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import dev.kotlinds.fluidsynthkmp.MidiFilePlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
    const val EVENT_STARTED = 101
    const val EVENT_PAUSED = 102
    const val EVENT_STOPPED = 103
    const val EVENT_COMPLETED = 104
    const val EVENT_ERROR = 199
    const val KEY_MIDI_FD = "audioengine.midi.fd"
    const val KEY_SF2_FD = "audioengine.sf2.fd"
    const val KEY_MESSAGE = "audioengine.message"
}

class FluidSynthEngineService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operationMutex = Mutex()
    @Volatile private var activePlayer: MidiFilePlayer? = null
    @Volatile private var activeMidiFile: File? = null
    @Volatile private var activeSoundFontFile: File? = null

    private val incomingMessenger by lazy {
        Messenger(Handler(Looper.getMainLooper()) { message ->
            val replyTo = message.replyTo
            serviceScope.launch {
                when (message.what) {
                    FluidSynthProtocol.CMD_PLAY -> handlePlay(message, replyTo)
                    FluidSynthProtocol.CMD_PAUSE -> handlePause(replyTo)
                    FluidSynthProtocol.CMD_RESUME -> handleResume(replyTo)
                    FluidSynthProtocol.CMD_STOP -> handleStop(replyTo)
                }
            }
            true
        })
    }

    override fun onBind(intent: Intent?): IBinder = incomingMessenger.binder

    private suspend fun handlePlay(message: Message, replyTo: Messenger?) {
        if (replyTo == null) return
        try {
            val bundle = message.data.apply {
                classLoader = ParcelFileDescriptor::class.java.classLoader
            }
            @Suppress("DEPRECATION")
            val midiDescriptor = bundle.getParcelable<ParcelFileDescriptor>(FluidSynthProtocol.KEY_MIDI_FD)
            @Suppress("DEPRECATION")
            val soundFontDescriptor = bundle.getParcelable<ParcelFileDescriptor>(FluidSynthProtocol.KEY_SF2_FD)
            require(midiDescriptor != null) { "LumpForge no envió el archivo MIDI." }
            require(soundFontDescriptor != null) {
                "FluidSynth necesita un SoundFont .sf2. Selecciónalo en Ajustes de LumpForge."
            }

            operationMutex.withLock {
                releaseCurrentLocked()
                val midiFile = File(cacheDir, "lumpforge-input.mid")
                val soundFontFile = File(cacheDir, "lumpforge-input.sf2")
                activeMidiFile = midiFile
                activeSoundFontFile = soundFontFile
                copyDescriptor(midiDescriptor, midiFile)
                copyDescriptor(soundFontDescriptor, soundFontFile)
                require(midiFile.length() >= 14L) { "El archivo MIDI recibido está incompleto." }
                require(soundFontFile.length() >= 12L) { "El SoundFont recibido está incompleto." }

                val player = MidiFilePlayer(soundFontFile.absolutePath, midiFile.absolutePath, 44_100)
                activePlayer = player
                player.play {
                    serviceScope.launch {
                        operationMutex.withLock {
                            if (activePlayer === player) releaseCurrentLocked()
                        }
                        sendEvent(replyTo, FluidSynthProtocol.EVENT_COMPLETED)
                    }
                }
            }
            sendEvent(replyTo, FluidSynthProtocol.EVENT_STARTED)
        } catch (error: Exception) {
            runCatching {
                operationMutex.withLock { releaseCurrentLocked() }
            }
            sendEvent(replyTo, FluidSynthProtocol.EVENT_ERROR,
                error.localizedMessage ?: "FluidSynth no pudo iniciar la reproducción.")
        }
    }

    private suspend fun handlePause(replyTo: Messenger?) {
        try {
            operationMutex.withLock { activePlayer?.pause() }
            sendEvent(replyTo, FluidSynthProtocol.EVENT_PAUSED)
        } catch (error: Exception) {
            sendEvent(replyTo, FluidSynthProtocol.EVENT_ERROR, error.localizedMessage)
        }
    }

    private suspend fun handleResume(replyTo: Messenger?) {
        try {
            val player = operationMutex.withLock {
                activePlayer ?: throw IllegalStateException("No hay ninguna pista FluidSynth cargada.")
            }
            player.play {
                serviceScope.launch {
                    operationMutex.withLock {
                        if (activePlayer === player) releaseCurrentLocked()
                    }
                    sendEvent(replyTo, FluidSynthProtocol.EVENT_COMPLETED)
                }
            }
            sendEvent(replyTo, FluidSynthProtocol.EVENT_STARTED)
        } catch (error: Exception) {
            sendEvent(replyTo, FluidSynthProtocol.EVENT_ERROR, error.localizedMessage)
        }
    }

    private suspend fun handleStop(replyTo: Messenger?) {
        operationMutex.withLock { releaseCurrentLocked() }
        sendEvent(replyTo, FluidSynthProtocol.EVENT_STOPPED)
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
    }

    private fun sendEvent(target: Messenger?, event: Int, detail: String? = null) {
        if (target == null) return
        runCatching {
            val reply = Message.obtain(null, event)
            if (detail != null) reply.data = Bundle().apply {
                putString(FluidSynthProtocol.KEY_MESSAGE, detail)
            }
            target.send(reply)
        }
    }

    override fun onDestroy() {
        runCatching {
            activePlayer?.let { player ->
                runCatching { player.stop() }
                runCatching { player.close() }
            }
            activePlayer = null
            activeMidiFile?.delete()
            activeSoundFontFile?.delete()
        }
        serviceScope.cancel()
        super.onDestroy()
    }
}
