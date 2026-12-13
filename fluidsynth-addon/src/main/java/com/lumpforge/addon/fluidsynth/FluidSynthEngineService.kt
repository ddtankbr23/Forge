package com.lumpforge.addon.fluidsynth

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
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
    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "lumpforge_fluidsynth_playback"
        private const val NOTIFICATION_ID = 4701
        private const val TAG = "LumpForgeFluidSynth"
    }

    private val incomingMessenger by lazy {
        Messenger(Handler(Looper.getMainLooper()) { message ->
            // Message objects are recycled by Android as soon as this Handler returns.
            // Snapshot every field needed by background work before returning.
            val command = message.what
            val replyTo = message.replyTo
            val senderUid = message.sendingUid
            Log.i(TAG, "Messenger recibió what=$command, uid=$senderUid, replyTo=${replyTo != null}")

            val trusted = runCatching { isTrustedClient(senderUid) }
                .getOrElse { error ->
                    Log.e(TAG, "No se pudo validar la firma del cliente", error)
                    false
                }
            if (!trusted) {
                val detail = "Acceso denegado: UID=$senderUid; la firma del cliente no coincide con FluidSynth."
                Log.e(TAG, detail)
                sendEvent(replyTo, FluidSynthProtocol.EVENT_ERROR, detail)
                runCatching { updatePlaybackNotification("IPC rejected: signature check failed") }
                return@Handler true
            }

            when (command) {
                FluidSynthProtocol.CMD_PING -> {
                    val detail = "Canal Messenger confirmado. Cliente UID=$senderUid; firma compatible."
                    Log.i(TAG, detail)
                    sendEvent(replyTo, FluidSynthProtocol.EVENT_PONG, detail)
                    runCatching { updatePlaybackNotification("Messenger connected to LumpForge") }
                }
                FluidSynthProtocol.CMD_PLAY -> {
                    // Unparcel the file descriptors while the incoming Message is still valid.
                    // Do not read message.data from a coroutine after this Handler returns.
                    val descriptors = try {
                        readPlayDescriptors(message)
                    } catch (error: Exception) {
                        val detail = "No se pudieron extraer los archivos del mensaje PLAY: ${error.localizedMessage ?: error.javaClass.simpleName}."
                        Log.e(TAG, detail, error)
                        sendEvent(replyTo, FluidSynthProtocol.EVENT_ERROR, detail)
                        return@Handler true
                    }

                    sendEvent(
                        replyTo,
                        FluidSynthProtocol.EVENT_PROGRESS,
                        "IPC confirmado. FluidSynth recibió PLAY y los dos descriptores de archivo."
                    )
                    runCatching { updatePlaybackNotification("PLAY received; MIDI and SoundFont descriptors captured") }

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
                        "FluidSynth recibió un comando desconocido: $command."
                    )
                }
            }
            true
        })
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
                "LumpForge no envió el descriptor del archivo MIDI."
            }
            require(soundFontDescriptor != null) {
                "LumpForge no envió el descriptor del SoundFont .sf2."
            }
            return PlayDescriptors(requireNotNull(midiDescriptor), requireNotNull(soundFontDescriptor))
        } catch (error: Exception) {
            runCatching { midiDescriptor?.close() }
            runCatching { soundFontDescriptor?.close() }
            throw error
        }
    }

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "FluidSynth playback",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps LumpForge MIDI playback active."
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            NOTIFICATION_ID,
            buildPlaybackNotification("Preparing MIDI playback…"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.i(TAG, "onBind action=${intent?.action}")
        runCatching { updatePlaybackNotification("Service bound; waiting for IPC handshake") }
        return incomingMessenger.binder
    }

    private fun buildPlaybackNotification(status: String): Notification {
        return Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("LumpForge · FluidSynth")
            .setContentText(status)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updatePlaybackNotification(status: String) {
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            buildPlaybackNotification(status)
        )
    }

    private fun stopPlaybackForeground() {
        mainHandler.post {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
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
        var stage = "preparando los descriptores capturados por Messenger"
        try {
            stage = "esperando el turno de inicialización del motor"
            sendProgress(replyTo, "Archivos recibidos. Preparando el almacenamiento privado del complemento.")
            val player = operationMutex.withLock {
                completionMonitor?.cancel()
                completionMonitor = null
                releaseCurrentLocked()
                val midiFile = File(cacheDir, "lumpforge-input.mid")
                val soundFontFile = File(cacheDir, "lumpforge-input.sf2")
                activeMidiFile = midiFile
                activeSoundFontFile = soundFontFile

                stage = "copiando el archivo MIDI"
                sendProgress(replyTo, "Copiando la pista MIDI al almacenamiento privado.")
                copyDescriptor(midiDescriptor, midiFile)
                require(midiFile.length() >= 14L) { "El archivo MIDI recibido está incompleto." }

                stage = "copiando el SoundFont"
                sendProgress(replyTo, "Copiando SoundFont .sf2 al almacenamiento privado.")
                copyDescriptor(soundFontDescriptor, soundFontFile)
                require(soundFontFile.length() >= 12L) { "El SoundFont recibido está incompleto." }

                val midiKb = midiFile.length() / 1024.0
                val sf2Mb = soundFontFile.length() / (1024.0 * 1024.0)
                stage = "inicializando FluidSynth, abriendo el controlador de audio y cargando el SoundFont/MIDI"
                sendProgress(
                    replyTo,
                    String.format(
                        java.util.Locale.ROOT,
                        "Archivos copiados (MIDI %.1f KB; SoundFont %.1f MB). Inicializando sintetizador, salida de audio y secuencia MIDI.",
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

                stage = "iniciando la reproducción MIDI en el motor nativo"
                sendProgress(replyTo, "El motor terminó su inicialización. Enviando la orden de reproducción MIDI.")
                createdPlayer.play()
                createdPlayer
            }
            stage = "confirmando el estado de reproducción"
            updatePlaybackNotification("Playing MIDI music")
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
                "Falló la etapa «$stage»: ${error.localizedMessage ?: error.javaClass.simpleName}."
            )
            stopPlaybackForeground()
        } finally {
            // The streams normally close these descriptors during copying. This
            // also covers failures that happen before one or both copies begin.
            runCatching { midiDescriptor.close() }
            runCatching { soundFontDescriptor.close() }
        }
    }

    private suspend fun handlePause(replyTo: Messenger?) {
        try {
            operationMutex.withLock {
                val player = activePlayer
                    ?: throw IllegalStateException("No hay ninguna pista FluidSynth cargada.")
                player.pause()
                playbackPaused = true
            }
            updatePlaybackNotification("MIDI music paused")
            sendEvent(replyTo, FluidSynthProtocol.EVENT_PAUSED)
        } catch (error: Exception) {
            sendEvent(replyTo, FluidSynthProtocol.EVENT_ERROR, error.localizedMessage)
        }
    }

    private suspend fun handleResume(replyTo: Messenger?) {
        try {
            operationMutex.withLock {
                val player = activePlayer
                    ?: throw IllegalStateException("No hay ninguna pista FluidSynth cargada.")
                player.play()
                playbackPaused = false
            }
            updatePlaybackNotification("Playing MIDI music")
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
        stopPlaybackForeground()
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
                        stopPlaybackForeground()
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
        runCatching { updatePlaybackNotification(detail) }
    }

    private fun sendEvent(target: Messenger?, event: Int, detail: String? = null) {
        if (target == null) {
            Log.e(TAG, "No se puede responder: replyTo es null (event=$event).")
            return
        }
        runCatching {
            val reply = Message.obtain(null, event)
            if (detail != null) reply.data = Bundle().apply {
                putString(FluidSynthProtocol.KEY_MESSAGE, detail)
            }
            target.send(reply)
            Log.i(TAG, "Evento enviado event=$event: ${detail ?: "(sin detalle)"}")
        }.onFailure { error ->
            Log.e(TAG, "Falló el envío del evento $event al cliente", error)
        }
    }

    override fun onDestroy() {
        completionMonitor?.cancel()
        completionMonitor = null
        runCatching {
            activePlayer?.let { player ->
                runCatching { player.stop() }
                runCatching { player.close() }
            }
            activePlayer = null
            activeMidiFile?.delete()
            activeSoundFontFile?.delete()
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        serviceScope.cancel()
        super.onDestroy()
    }
}
