package com.lumpforge.app

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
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
    const val CMD_PING = 5
    const val EVENT_STARTED = 101
    const val EVENT_PAUSED = 102
    const val EVENT_STOPPED = 103
    const val EVENT_COMPLETED = 104
    const val EVENT_RECONNECTING = 105
    const val EVENT_PROGRESS = 106
    const val EVENT_PONG = 107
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
    private val mainHandler = Handler(Looper.getMainLooper())
    private var remoteMessenger: Messenger? = null
    private var connection: ServiceConnection? = null
    private var activeServiceIntent: Intent? = null
    private var serviceStartedForBinding = false
    private var isBound = false
    private var isClosed = true
    private var targetPackageName: String? = null
    private var bindingRetryCount = 0
    private var initialConnectionTimeout: Runnable? = null
    private var handshakeTimeout: Runnable? = null
    private var playRequestTimeout: Runnable? = null
    private var lastEngineProgress = "Esperando respuesta del complemento."
    private var pendingMidiFile: File? = null
    private var pendingSoundFontUri: Uri? = null
    private var wakeActivityLaunched = false
    private var wakeRetryIndex = 0
    private var wakeBindRetry: Runnable? = null

    private companion object {
        // Simple class name of the add-on's invisible activity (same package as the service).
        const val WAKE_ACTIVITY_NAME = "EngineWakeActivity"

        // Extra bind attempts, spaced out, after the wake activity has been opened.
        val WAKE_RETRY_DELAYS_MS = longArrayOf(400L, 900L, 1_600L)
    }

    private val incomingMessenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        val detail = message.data?.getString(AudioEngineProtocol.KEY_MESSAGE)
        when (message.what) {
            AudioEngineProtocol.EVENT_PROGRESS -> {
                lastEngineProgress = detail ?: "El complemento está procesando la pista."
                remoteMessenger?.let(::armPlayRequestTimeout)
            }
            AudioEngineProtocol.EVENT_PONG -> {
                handshakeTimeout?.let(mainHandler::removeCallbacks)
                handshakeTimeout = null
                lastEngineProgress = detail ?: "Canal IPC confirmado; enviando la pista MIDI."
                sendPlayRequest()
            }
            AudioEngineProtocol.EVENT_STARTED,
            AudioEngineProtocol.EVENT_ERROR -> {
                handshakeTimeout?.let(mainHandler::removeCallbacks)
                handshakeTimeout = null
                playRequestTimeout?.let(mainHandler::removeCallbacks)
                playRequestTimeout = null
            }
        }
        onEvent(message.what, detail)
        if (message.what == AudioEngineProtocol.EVENT_STOPPED ||
            message.what == AudioEngineProtocol.EVENT_COMPLETED ||
            message.what == AudioEngineProtocol.EVENT_ERROR
        ) {
            disconnect(sendStop = false)
        }
        true
    })

    fun start(
        packageName: String,
        serviceName: String,
        midiFile: File,
        soundFontUri: Uri
    ): Boolean {
        disconnect(sendStop = true)
        isClosed = false
        targetPackageName = packageName
        bindingRetryCount = 0
        wakeActivityLaunched = false
        wakeRetryIndex = 0
        pendingMidiFile = midiFile
        pendingSoundFontUri = soundFontUri
        return bindToEngine(packageName, serviceName)
    }

    private fun bindToEngine(packageName: String, serviceName: String): Boolean {
        val normalizedServiceName = when {
            serviceName.startsWith(".") -> packageName + serviceName
            !serviceName.contains(".") -> "$packageName.$serviceName"
            else -> serviceName
        }
        val serviceIntent = Intent(AudioEngineProtocol.ACTION_BIND)
            .setComponent(ComponentName(packageName, normalizedServiceName))
        activeServiceIntent = serviceIntent

        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (isClosed || connection !== this) return
                initialConnectionTimeout?.let(mainHandler::removeCallbacks)
                initialConnectionTimeout = null

                // If startService() succeeded, drop the started state now so the
                // established binding alone owns the service lifetime.
                if (serviceStartedForBinding) {
                    runCatching { appContext.stopService(serviceIntent) }
                    serviceStartedForBinding = false
                }

                handshakeTimeout?.let(mainHandler::removeCallbacks)
                handshakeTimeout = null
                playRequestTimeout?.let(mainHandler::removeCallbacks)
                playRequestTimeout = null
                remoteMessenger = Messenger(binder)
                sendHandshake()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (isClosed || connection !== this) return
                remoteMessenger = null
                playRequestTimeout?.let(mainHandler::removeCallbacks)
                playRequestTimeout = null
                onEvent(
                    AudioEngineProtocol.EVENT_RECONNECTING,
                    "FluidSynth perdió temporalmente la conexión. Android está intentando reiniciar el complemento; el vínculo se mantiene."
                )
            }

            override fun onBindingDied(name: ComponentName) {
                if (isClosed || connection !== this) return
                remoteMessenger = null
                initialConnectionTimeout?.let(mainHandler::removeCallbacks)
                initialConnectionTimeout = null
                handshakeTimeout?.let(mainHandler::removeCallbacks)
                handshakeTimeout = null
                playRequestTimeout?.let(mainHandler::removeCallbacks)
                playRequestTimeout = null

                connection = null
                if (isBound) runCatching { appContext.unbindService(this) }
                isBound = false
                stopPendingServiceStart()

                if (bindingRetryCount < 3 && pendingMidiFile != null) {
                    bindingRetryCount++
                    val retryDelay = 500L * (1 shl (bindingRetryCount - 1))
                    mainHandler.postDelayed({
                        if (!isClosed && connection == null) {
                            bindToEngine(targetPackageName ?: packageName, serviceName)
                        }
                    }, retryDelay)
                } else {
                    onEvent(
                        AudioEngineProtocol.EVENT_ERROR,
                        "Android invalidó varias veces el vínculo con FluidSynth. Comprueba que el complemento siga instalado y vuelve a intentarlo."
                    )
                    disconnect(sendStop = false)
                }
            }

            override fun onNullBinding(name: ComponentName) {
                if (connection !== this) return
                onEvent(
                    AudioEngineProtocol.EVENT_ERROR,
                    "El complemento FluidSynth no publicó un servicio de audio disponible."
                )
                disconnect(sendStop = false)
            }
        }

        connection = serviceConnection
        return try {
            // Start explicitly from the user's Play action, then establish a binding.
            // startService() returns null when Android (or an OEM autostart/battery
            // policy) refuses to start the service. That is not fatal: the binding
            // below, with BIND_AUTO_CREATE, can still create it. So the result is only
            // recorded for diagnostics and the bind decides success or failure.
            val startedComponent: ComponentName? = appContext.startService(serviceIntent)
            serviceStartedForBinding = startedComponent != null

            isBound = appContext.bindService(
                serviceIntent,
                serviceConnection,
                Context.BIND_AUTO_CREATE
            )

            if (!isBound) {
                stopPendingServiceStart()
                // A refused bind still registers the connection; release it before retrying.
                runCatching { appContext.unbindService(serviceConnection) }
                connection = null

                // Vendor start managers (HiOS, MIUI, ...) can refuse to cold-start another
                // app's service. Opening the add-on's invisible activity brings its process
                // up; the bind is then retried a few times.
                if (scheduleBindRetryViaWakeActivity(packageName, normalizedServiceName, serviceName)) {
                    return true
                }

                val diagnostics = runCatching {
                    val component = ComponentName(packageName, normalizedServiceName)
                    val info = appContext.packageManager.getServiceInfo(component, 0)
                    val resolved = appContext.packageManager.resolveService(
                        serviceIntent,
                        PackageManager.MATCH_DEFAULT_ONLY
                    )?.serviceInfo != null
                    val stopped = ((info.applicationInfo?.flags ?: 0) and
                        ApplicationInfo.FLAG_STOPPED) != 0
                    "startService=${startedComponent ?: "null"}; servicio resuelto=$resolved; " +
                        "habilitado=${info.enabled}; exportado=${info.exported}; " +
                        "permiso=${info.permission ?: "ninguno"}; paquete detenido=$stopped; " +
                        "actividad puente=$wakeActivityLaunched; " +
                        "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} " +
                        "(API ${Build.VERSION.SDK_INT})"
                }.getOrElse { error ->
                    "Android tampoco pudo consultar el componente: ${error.javaClass.simpleName}: ${error.localizedMessage}"
                }
                onEvent(
                    AudioEngineProtocol.EVENT_ERROR,
                    "Android no pudo enlazar el servicio FluidSynth. Si tu teléfono tiene gestión de " +
                        "inicio automático (Tecno, Xiaomi, etc.), actívala para «LumpForge FluidSynth " +
                        "Engine» en Ajustes → Aplicaciones. $diagnostics"
                )
                disconnect(sendStop = false)
            } else {
                val timeout = Runnable {
                    if (!isClosed && connection === serviceConnection && remoteMessenger == null) {
                        onEvent(
                            AudioEngineProtocol.EVENT_ERROR,
                            "Android inició FluidSynth, pero no entregó el vínculo en 15 segundos. Comprueba el servicio del complemento."
                        )
                        disconnect(sendStop = false)
                    }
                }
                initialConnectionTimeout = timeout
                mainHandler.postDelayed(timeout, 15_000)
            }
            isBound
        } catch (error: Exception) {
            stopPendingServiceStart()
            connection = null
            isBound = false
            val detail = when (error) {
                is SecurityException ->
                    "Android rechazó el inicio o el permiso del servicio FluidSynth: ${error.localizedMessage ?: "sin detalle"}"
                else ->
                    "Error al iniciar o enlazar con FluidSynth: ${error.javaClass.simpleName}: ${error.localizedMessage ?: "sin detalle"}"
            }
            onEvent(AudioEngineProtocol.EVENT_ERROR, detail)
            disconnect(sendStop = false)
            false
        }
    }

    /**
     * Opens the add-on's invisible activity once (so its process is running) and
     * schedules another bind attempt. Returns false when there is nothing left to try.
     */
    private fun scheduleBindRetryViaWakeActivity(
        packageName: String,
        serviceClassName: String,
        serviceName: String
    ): Boolean {
        if (isClosed || pendingMidiFile == null) return false
        if (wakeRetryIndex >= WAKE_RETRY_DELAYS_MS.size) return false

        if (!wakeActivityLaunched) {
            val activityName = serviceClassName.substringBeforeLast('.', packageName) +
                "." + WAKE_ACTIVITY_NAME
            val wakeIntent = Intent()
                .setComponent(ComponentName(packageName, activityName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            try {
                appContext.startActivity(wakeIntent)
                wakeActivityLaunched = true
            } catch (error: Exception) {
                // Older add-on without the activity, or Android refused the launch.
                return false
            }
        }

        val retry = Runnable {
            wakeBindRetry = null
            if (!isClosed && connection == null && pendingMidiFile != null) {
                bindToEngine(targetPackageName ?: packageName, serviceName)
            }
        }
        wakeBindRetry = retry
        mainHandler.postDelayed(retry, WAKE_RETRY_DELAYS_MS[wakeRetryIndex++])
        return true
    }

    private fun stopPendingServiceStart() {
        val intent = activeServiceIntent
        if (serviceStartedForBinding && intent != null) {
            runCatching { appContext.stopService(intent) }
        }
        serviceStartedForBinding = false
    }

    private fun sendHandshake() {
        val remote = remoteMessenger ?: return
        try {
            remote.send(Message.obtain(null, AudioEngineProtocol.CMD_PING).apply {
                replyTo = incomingMessenger
            })
            handshakeTimeout?.let(mainHandler::removeCallbacks)
            val timeout = Runnable {
                if (!isClosed && remoteMessenger === remote && pendingMidiFile != null) {
                    val detail = "El servicio se enlazó, pero no respondió al PING de Messenger en 10 segundos. No se ha enviado todavía el archivo MIDI."

                    disconnect(sendStop = false)
                    onEvent(AudioEngineProtocol.EVENT_ERROR, detail)
                }
            }
            handshakeTimeout = timeout
            mainHandler.postDelayed(timeout, 10_000)
        } catch (error: Exception) {
            val detail = "No se pudo comprobar el canal Messenger de FluidSynth: ${error.localizedMessage ?: error.javaClass.simpleName}."

            disconnect(sendStop = false)
            onEvent(AudioEngineProtocol.EVENT_ERROR, detail)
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
            lastEngineProgress = "Orden PLAY enviada; esperando que FluidSynth informe su primera etapa."
            remote.send(Message.obtain(null, AudioEngineProtocol.CMD_PLAY).apply {
                this.data = data
                replyTo = incomingMessenger
            })
            armPlayRequestTimeout(remote)
        } catch (error: Exception) {
            val detail = error.localizedMessage
                ?: "No se pudieron enviar MIDI y SoundFont al complemento."
            disconnect(sendStop = false)
            onEvent(AudioEngineProtocol.EVENT_ERROR, detail)
        } finally {
            runCatching { midiFd?.close() }
            runCatching { sf2Fd?.close() }
        }
    }

    private fun armPlayRequestTimeout(remote: Messenger) {
        playRequestTimeout?.let(mainHandler::removeCallbacks)
        val timeout = Runnable {
            if (!isClosed && remoteMessenger === remote && pendingMidiFile != null) {
                val detail = "FluidSynth no confirmó el inicio dentro del plazo sin avances. Última etapa: $lastEngineProgress"

                disconnect(sendStop = false)
                onEvent(AudioEngineProtocol.EVENT_ERROR, detail)
            }
        }
        playRequestTimeout = timeout
        // Each progress update restarts this inactivity timer. Large SoundFonts
        // can take longer to load on low-memory devices without appearing frozen.
        mainHandler.postDelayed(timeout, 60_000)
    }

    fun pause() = sendCommand(AudioEngineProtocol.CMD_PAUSE)
    fun resume() = sendCommand(AudioEngineProtocol.CMD_RESUME)

    fun stop() {
        // A disconnected service cannot receive STOP. Close this binding cleanly;
        // a later play request will establish a fresh connection.
        if (remoteMessenger == null) {
            disconnect(sendStop = true)
            onEvent(AudioEngineProtocol.EVENT_STOPPED, "Reproducción detenida durante la reconexión.")
        } else {
            // Keep the Messenger bound until the engine confirms that playback stopped.
            sendCommand(AudioEngineProtocol.CMD_STOP)
        }
    }

    fun finish() = disconnect(sendStop = false)
    fun close() = disconnect(sendStop = true)

    private fun sendCommand(command: Int) {
        try {
            remoteMessenger?.send(Message.obtain(null, command).apply {
                replyTo = incomingMessenger
            }) ?: throw IllegalStateException("El complemento FluidSynth no está conectado.")
        } catch (error: Exception) {
            val detail = error.localizedMessage
                ?: "No se pudo enviar el comando al motor de audio."

            disconnect(sendStop = false)
            onEvent(AudioEngineProtocol.EVENT_ERROR, detail)
        }
    }

    private fun disconnect(sendStop: Boolean) {
        isClosed = true
        wakeBindRetry?.let(mainHandler::removeCallbacks)
        wakeBindRetry = null
        initialConnectionTimeout?.let(mainHandler::removeCallbacks)
        initialConnectionTimeout = null
        handshakeTimeout?.let(mainHandler::removeCallbacks)
        handshakeTimeout = null
        playRequestTimeout?.let(mainHandler::removeCallbacks)
        playRequestTimeout = null

        if (sendStop) {
            remoteMessenger?.let { remote ->
                runCatching {
                    remote.send(Message.obtain(null, AudioEngineProtocol.CMD_STOP))
                }
            }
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

        // If the connection never completed, remove the temporary started state.
        // After onServiceConnected the flag is already false: the service is
        // bound-only and will be destroyed when the last client unbinds.
        stopPendingServiceStart()
        activeServiceIntent = null
    }
}
