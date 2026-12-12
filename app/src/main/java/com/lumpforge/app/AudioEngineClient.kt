package com.lumpforge.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import java.io.File

private object AudioEngineProtocol {
    const val ACTION_BIND = "com.lumpforge.audioengine.BIND"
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

class AudioEngineClient(
    context: Context,
    private val onEvent: (event: Int, message: String?) -> Unit
) {
    private val appContext = context.applicationContext
    private var remoteMessenger: Messenger? = null
    private var connection: ServiceConnection? = null
    private var isBound = false
    private var pendingMidiFile: File? = null
    private var pendingSoundFontUri: Uri? = null

    private val incomingMessenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        onEvent(message.what, message.data?.getString(AudioEngineProtocol.KEY_MESSAGE))
        if (message.what == AudioEngineProtocol.EVENT_STOPPED ||
            message.what == AudioEngineProtocol.EVENT_COMPLETED ||
            message.what == AudioEngineProtocol.EVENT_ERROR
        ) {
            disconnect(sendStop = false)
        }
        true
    })

    fun start(packageName: String, midiFile: File, soundFontUri: Uri): Boolean {
        disconnect(sendStop = true)
        pendingMidiFile = midiFile
        pendingSoundFontUri = soundFontUri

        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                remoteMessenger = Messenger(binder)
                sendPlayRequest()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                remoteMessenger = null
                disconnect(sendStop = false)
                onEvent(AudioEngineProtocol.EVENT_ERROR, "El complemento FluidSynth se desconectó.")
            }

            override fun onBindingDied(name: ComponentName) {
                remoteMessenger = null
                disconnect(sendStop = false)
                onEvent(AudioEngineProtocol.EVENT_ERROR, "Se perdió el vínculo con FluidSynth.")
            }
        }
        connection = serviceConnection

        return try {
            isBound = appContext.bindService(
                Intent(AudioEngineProtocol.ACTION_BIND).setPackage(packageName),
                serviceConnection,
                Context.BIND_AUTO_CREATE
            )
            if (!isBound) onEvent(
                AudioEngineProtocol.EVENT_ERROR,
                "Android no pudo enlazar con el servicio FluidSynth."
            )
            isBound
        } catch (error: Exception) {
            disconnect(sendStop = false)
            onEvent(AudioEngineProtocol.EVENT_ERROR,
                error.localizedMessage ?: "No se pudo enlazar con FluidSynth.")
            false
        }
    }

    private fun sendPlayRequest() {
        val remote = remoteMessenger ?: return
        val midiFile = pendingMidiFile ?: return
        val sf2Uri = pendingSoundFontUri ?: return
        var midiFd: ParcelFileDescriptor? = null
        var sf2Fd: ParcelFileDescriptor? = null
        try {
            midiFd = ParcelFileDescriptor.open(midiFile, ParcelFileDescriptor.MODE_READ_ONLY)
            sf2Fd = appContext.contentResolver.openFileDescriptor(sf2Uri, "r")
                ?: throw IllegalStateException("Android no pudo abrir el SoundFont seleccionado.")
            val data = Bundle().apply {
                putParcelable(AudioEngineProtocol.KEY_MIDI_FD, midiFd)
                putParcelable(AudioEngineProtocol.KEY_SF2_FD, sf2Fd)
            }
            remote.send(Message.obtain(null, AudioEngineProtocol.CMD_PLAY).apply {
                this.data = data
                replyTo = incomingMessenger
            })
        } catch (error: Exception) {
            onEvent(AudioEngineProtocol.EVENT_ERROR,
                error.localizedMessage ?: "No se pudieron enviar MIDI y SoundFont al complemento.")
        } finally {
            runCatching { midiFd?.close() }
            runCatching { sf2Fd?.close() }
        }
    }

    fun pause() = sendCommand(AudioEngineProtocol.CMD_PAUSE)
    fun resume() = sendCommand(AudioEngineProtocol.CMD_RESUME)

    fun stop() {
        // Keep the Messenger bound until the engine confirms that playback stopped.
        sendCommand(AudioEngineProtocol.CMD_STOP)
    }

    fun finish() = disconnect(sendStop = false)
    fun close() = disconnect(sendStop = true)

    private fun sendCommand(command: Int) {
        try {
            remoteMessenger?.send(Message.obtain(null, command).apply {
                replyTo = incomingMessenger
            })
        } catch (error: Exception) {
            onEvent(AudioEngineProtocol.EVENT_ERROR,
                error.localizedMessage ?: "No se pudo enviar el comando al motor de audio.")
        }
    }

    private fun disconnect(sendStop: Boolean) {
        if (sendStop) runCatching {
            remoteMessenger?.send(Message.obtain(null, AudioEngineProtocol.CMD_STOP))
        }
        remoteMessenger = null
        pendingMidiFile = null
        pendingSoundFontUri = null
        val currentConnection = connection
        connection = null
        if (isBound && currentConnection != null) {
            runCatching { appContext.unbindService(currentConnection) }
        }
        isBound = false
    }
}
