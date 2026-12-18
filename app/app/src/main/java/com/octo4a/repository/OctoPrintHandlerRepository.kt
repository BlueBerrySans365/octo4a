package com.octo4a.repository

import android.content.Context
import android.os.Environment
import com.octo4a.serial.VSPPty
import com.octo4a.utils.*
import com.octo4a.utils.preferences.MainPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.reflect.Field
import java.util.regex.Matcher
import java.util.regex.Pattern
import kotlin.math.max
import kotlin.math.roundToInt


enum class ServerStatus(val value: Int, val progress: Boolean = false) {
    DownloadingBootstrap(1),
    ExtractingBootstrap(2),
    BootingUp(3, true),
    Running(4),
    ShuttingDown(3, true),
    Stopped(5),
    Corrupted(6),
    InstallationError(7),
}

enum class ExtrasStatus {
    NotInstalled,
    Installing,
    Installed
}

data class UsbDeviceStatus(val isAttached: Boolean, val port: String = "")

fun ServerStatus.getInstallationProgress(): Int {
    return max(((value.toDouble() / 4) * 100).roundToInt(), 0)
}

fun ServerStatus.isInstallationFinished(): Boolean {
    return value == ServerStatus.Running.value
}

interface OctoPrintHandlerRepository {
    val serverState: StateFlow<ServerStatus>
    val installErrorDescription: StateFlow<String>
    val octoPrintVersion: StateFlow<String>
    val usbDeviceStatus: StateFlow<UsbDeviceStatus>
    val registeredExtensions: StateFlow<List<RegisteredExtension>>
    val cameraServerStatus: StateFlow<Boolean>
    val extrasStatus: StateFlow<ExtrasStatus>

    suspend fun beginInstallation()
    fun startOctoPrint()
    fun stopOctoPrint()
    fun startSSH()
    fun stopSSH()
    fun installExtras()
    fun usbAttached(port: String)
    fun getExtrasStatus()
    fun usbDetached()
    fun resetSSHPassword(password: String)
    fun getConfigValue(value: String): String
    fun updateWebcamConfig()
    var isCameraServerRunning: Boolean
    val isSSHConfigured: Boolean
}

class OctoPrintHandlerRepositoryImpl(
    val context: Context,
    private val preferences: MainPreferences,
    private val logger: LoggerRepository,
    private val bootstrapRepository: BootstrapRepository,
    private val githubRepository: GithubRepository,
    private val extensionsRepository: ExtensionsRepository,
    private val fifoEventRepository: FIFOEventRepository
) : OctoPrintHandlerRepository {
    private val externalStorageSymlinkPath =
        Environment.getExternalStorageDirectory().path + "/OctoPrint"
    private val octoPrintStoragePath =
        "${context.getExternalFilesDir(null).absolutePath}/.octoprint"
    private val configFile by lazy {
        File("$octoPrintStoragePath/config.yaml")
    }
    private val octoprintPath = "/home/octoprint/octoprint-venv/bin/octoprint";
    private val octoprintVenvScript = "/home/octoprint/octoprint-venv/bin/activate";

    private val vspPty by lazy { VSPPty() }
    private val yaml by lazy { Yaml() }

    private var _serverState = MutableStateFlow(ServerStatus.DownloadingBootstrap)
    private var _installErrorDescription = MutableStateFlow("")
    private var _extensionsState = MutableStateFlow(listOf<RegisteredExtension>())
    private var _octoPrintVersion = MutableStateFlow("...")
    private var _usbDeviceStatus = MutableStateFlow(UsbDeviceStatus(false))
    private var _cameraServerStatus = MutableStateFlow(false)
    private var _extrasStatus = MutableStateFlow(ExtrasStatus.NotInstalled)
    private var wakeLock = Octo4aWakeLock(context, logger)

    private var octoPrintProcess: Process? = null
    private var fifoThread: Thread? = null

    override val serverState: StateFlow<ServerStatus> = _serverState
    override val installErrorDescription: StateFlow<String> = _installErrorDescription
    override val registeredExtensions: StateFlow<List<RegisteredExtension>> = _extensionsState
    override val octoPrintVersion: StateFlow<String> = _octoPrintVersion
    override val usbDeviceStatus: StateFlow<UsbDeviceStatus> = _usbDeviceStatus
    override val cameraServerStatus: StateFlow<Boolean> = _cameraServerStatus
    override val extrasStatus: StateFlow<ExtrasStatus> = _extrasStatus

    override var isCameraServerRunning: Boolean
        get() = _cameraServerStatus.value
        set(value) {
            _cameraServerStatus.value = value
        }

    override suspend fun beginInstallation() {
        try {
            withContext(Dispatchers.IO) {
                if (!bootstrapRepository.isBootstrapInstalled) {
                    val octoPrintRelease = githubRepository.getNewestRelease("OctoPrint/OctoPrint")
                    _octoPrintVersion.emit(octoPrintRelease.tagName)

                    logger.log { "No bootstrap detected, proceeding with installation" }
                    _serverState.emit(ServerStatus.DownloadingBootstrap)
                    bootstrapRepository.downloadBootstrap()
                    _serverState.emit(ServerStatus.ExtractingBootstrap)
                    bootstrapRepository.extractBootstrap()
                    logger.log { "Bootstrap installed" }
                    _serverState.emit(ServerStatus.BootingUp)
                    insertInitialConfig()
                    startOctoPrint()
                    logger.log { "Dependencies installed" }
                } else {
                    getExtrasStatus()
                    startOctoPrint()
                    if (preferences.enableSSH) {
                        logger.log { "Enabling ssh" }
                        startSSH()
                    }
                    extensionsRepository.startUpNecessaryExtensions()
                }
            }
        } catch (e: java.lang.Exception) {
            _serverState.emit(ServerStatus.InstallationError)
            _installErrorDescription.emit(e.toString())
            val sw = StringWriter()
            val pw = PrintWriter(sw)
            e.printStackTrace(pw)

            logger.log { "An exception has occurred at:\n$sw\nException:\n${e.toString()}" }
        }
    }

    override fun getExtrasStatus() {
        val file = File("/data/data/com.octo4a/files/bootstrap/bootstrap/usr/bin/g++")

        if (file.exists()) {
            _extrasStatus.value = ExtrasStatus.Installed
        } else if (_extrasStatus.value != ExtrasStatus.Installing) {
            _extrasStatus.value = ExtrasStatus.NotInstalled
        }
    }

    override fun installExtras() {
        if (_extrasStatus.value == ExtrasStatus.NotInstalled) {
            Thread {
                _extrasStatus.value = ExtrasStatus.Installing
                try {
                    retryOperation(logger, maxRetries = 2) {
                        bootstrapRepository.runCommand("curl -s https://raw.githubusercontent.com/BlueBerrySans365/octo4a/master/scripts/setup-plugin-extras.sh | bash -s")
                            .waitAndPrintOutput(
                                logger
                            )
                    }
                } catch (e: java.lang.Exception) {
                    logger.log { "Failed to install plugin extras: $e" }
                }

                _extrasStatus.value = ExtrasStatus.Installed
            }.start()
        }
    }

    fun getPid(p: Process): Int {
        var pid = -1
        try {
            val f: Field = p.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            pid = f.getInt(p)
            f.isAccessible = false
        } catch (ignored: Throwable) {
            pid = try {
                val m: Matcher = Pattern.compile("pid=(\\d+)").matcher(p.toString())
                if (m.find()) m.group(1).toInt() else -1
            } catch (ignored2: Throwable) {
                -1
            }
        }
        return pid
    }

    override fun startOctoPrint() {
        if (!isInstalledProperly) {
            _serverState.value = ServerStatus.Corrupted
            return
        }

        wakeLock.acquire()

        if (octoPrintProcess != null && octoPrintProcess!!.isRunning()) {
            logger.log { "Failed to start. OctoPrint already running." }
            return
        }
        bootstrapRepository.run {
            vspPty.createEventPipe()
        }
        _serverState.value = ServerStatus.BootingUp
        octoPrintProcess =
            bootstrapRepository.runCommand("LD_PRELOAD=/home/octoprint/ioctl-hook.so ${octoprintPath} serve -b /mnt/external/.octoprint --iknowwhatimdoing")
        Thread {
            try {
                octoPrintProcess!!.inputStream.reader().forEachLine {
                    logger.log(this, LogType.OCTOPRINT) { it }

                    // TODO: Perhaps find a better way to handle it. Maybe some through plugin?
                    if (it.contains("Listening on")) {
                        _serverState.value = ServerStatus.Running
                    }
                }
            } catch (e: Throwable) {
                // A transient I/O error on this stream (plausible under proot/ptrace
                // emulation) doesn't mean the OctoPrint process itself died -- just stop
                // reading its output instead of force-killing a possibly-healthy print.
                logger.log(this) { "Error reading OctoPrint output, leaving the server process running: ${e.message}" }
            }
        }.start()
        if (fifoThread?.isAlive != true) {
            fifoThread = Thread {
                fifoEventRepository.handleFifoEvents()
            }
            fifoThread?.start()
        }
    }

    override fun getConfigValue(value: String): String {
        return bootstrapRepository.runCommand("$octoprintPath config get $value")
            .getOutputAsString()
            .replace("\n", "")
            .removeSurrounding("'")
    }

    override fun stopOctoPrint() {
        wakeLock.remove()
        bootstrapRepository.runCommand("kill `pidof octoprint`")
        octoPrintProcess?.destroy()
        _serverState.value = ServerStatus.ShuttingDown
        Thread {
            while (!Thread.interrupted()) {
                Thread.sleep(500)

                if (octoPrintProcess?.isRunning() == false) {
                    _serverState.value = ServerStatus.Stopped
                    break;
                }
            }
        }.start()
    }

    override fun resetSSHPassword(password: String) {
        bootstrapRepository.runCommand("echo \"$password\" > /root/.octoCredentials")
        bootstrapRepository.resetSSHPassword(password)
    }

    override fun startSSH() {
        stopSSH()
        bootstrapRepository.runCommand("dropbear -F -R -p ${preferences.sshPort}")
    }

    override fun stopSSH() {
        // Kills ssh demon
        try {
            bootstrapRepository.runCommand("pkill dropbear").waitAndPrintOutput(logger)
            logger.log(this) { "killed dropbear" }
        } catch (e: java.lang.Exception) {
            logger.log(this) { "Killing dropbear failed: $e" }
        }
    }

    override fun usbAttached(port: String) {
        _usbDeviceStatus.value = UsbDeviceStatus(true, port)
    }

    override fun usbDetached() {
        _usbDeviceStatus.value = UsbDeviceStatus(false)
    }

    // Merges a plugin's settings into "plugins" rather than replacing it outright --
    // "plugins" is a shared key holding every installed plugin's settings.
    private fun mergePluginConfig(map: MutableMap<String, Any>, pluginId: String, config: Map<String, Any>) {
        @Suppress("UNCHECKED_CAST")
        val pluginsMap = (map["plugins"] as? Map<String, Any>)?.toMutableMap() ?: mutableMapOf()
        pluginsMap[pluginId] = config
        map["plugins"] = pluginsMap
    }

    data class WebcamSource(val enabled: Boolean, val stream: String, val snapshot: String)

    // Phone camera and external IP camera are mutually exclusive -- OctoPrint's classicwebcam
    // plugin only configures a single stream, so there's always exactly one active source.
    // IP camera takes priority if somehow both ended up set (shouldn't happen; the UI
    // enforces exclusivity when either is toggled on).
    private fun resolveWebcamSource(): WebcamSource {
        val ipCameraStreamUrl = preferences.ipCameraStreamUrl ?: ""
        return when {
            preferences.useIpCamera && ipCameraStreamUrl.isNotBlank() ->
                WebcamSource(true, ipCameraStreamUrl, preferences.ipCameraSnapshotUrl ?: "")
            preferences.enableCameraServer ->
                WebcamSource(true, "http://${context.ipAddress}:5001/mjpeg", "http://localhost:5001/snapshot")
            else -> WebcamSource(false, "", "")
        }
    }

    private fun applyWebcamConfig(map: MutableMap<String, Any>) {
        val source = resolveWebcamSource()

        // webcam.stream/snapshot (OctoPrint <2.0) moved to plugins.classicwebcam.* in 2.0+;
        // write both so this works regardless of which OctoPrint version is bundled.
        map["webcam"] = mapOf(
            "webcamEnabled" to source.enabled,
            "timelapseEnabled" to source.enabled,
            "ffmpeg" to "/usr/bin/ffmpeg",
            "stream" to source.stream,
            "snapshot" to source.snapshot
        )
        mergePluginConfig(map, "classicwebcam", mapOf("stream" to source.stream, "snapshot" to source.snapshot))
    }

    override fun updateWebcamConfig() {
        val map = getConfig()
        applyWebcamConfig(map)
        saveConfig(map)
    }

    private fun insertInitialConfig() {
        bootstrapRepository.ensureHomeDirectory()
        val map = getConfig()
        applyWebcamConfig(map)
        // serial.autorefresh/exclusive (OctoPrint <2.0) moved to printerConnection.autorefresh
        // and plugins.serial_connector.exclusive respectively in 2.0+; write both locations.
        map["serial"] = mapOf(
            "autorefresh" to false,
            "exclusive" to false
        )
        map["printerConnection"] = mapOf(
            "autorefresh" to false
        )
        mergePluginConfig(map, "serial_connector", mapOf("exclusive" to false))
        map["server"] = mapOf(
            "commands" to mapOf(
                "serverRestartCommand" to "echo \"{\\\"eventType\\\": \\\"restartServer\\\"}\" > /eventPipe",
                "systemShutdownCommand" to "echo \"{\\\"eventType\\\": \\\"stopServer\\\"}\" > /eventPipe"
            )
        )

        saveConfig(map)
    }

    private fun getConfig(): MutableMap<String, Any> {
        var output = emptyMap<String, Any>()
        if (configFile.exists()) {
            output = yaml.load(configFile.inputStream()) as Map<String, Any>
        } else {
            val file = File(octoPrintStoragePath)
            file.mkdirs()
            configFile.createNewFile()
        }

        return output.toMutableMap()
    }

    fun saveConfig(config: MutableMap<String, Any>) {
        val writer = FileWriter(configFile, false)

        yaml.dump(config, writer)
        writer.flush()
        writer.close()

        val backupFile = File("$octoPrintStoragePath/config.backup")
        backupFile.delete()
    }

    override val isSSHConfigured: Boolean
        get() = bootstrapRepository.isSSHConfigured

    // Validate installation
    val isInstalledProperly: Boolean
        get() = bootstrapRepository.runCommand("ls $octoprintPath && echo \"available\"").getOutputAsString()
            .contains("available")
}