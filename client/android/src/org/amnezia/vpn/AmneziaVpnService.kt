package org.amnezia.vpn

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import kotlin.LazyThreadSafetyMode.NONE
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.amnezia.vpn.protocol.BadConfigException
import org.amnezia.vpn.protocol.ProtocolState.CONNECTED
import org.amnezia.vpn.protocol.ProtocolState.CONNECTING
import org.amnezia.vpn.protocol.ProtocolState.DISCONNECTED
import org.amnezia.vpn.protocol.ProtocolState.DISCONNECTING
import org.amnezia.vpn.protocol.ProtocolState.RECONNECTING
import org.amnezia.vpn.protocol.ProtocolState.UNKNOWN
import org.amnezia.vpn.protocol.VPN_SESSION_NAME
import org.amnezia.vpn.protocol.VpnException
import org.amnezia.vpn.protocol.VpnStartException
import org.amnezia.vpn.protocol.putStatus
import org.amnezia.vpn.util.LoadLibraryException
import org.amnezia.vpn.util.Log
import org.amnezia.vpn.util.Prefs
import org.amnezia.vpn.util.net.InetNetwork
import org.amnezia.vpn.util.net.NetworkState
import org.amnezia.vpn.util.net.TrafficStats
import org.json.JSONException
import org.json.JSONObject

private const val TAG = "AmneziaVpnService"

const val ACTION_DISCONNECT = "org.amnezia.vpn.action.disconnect"
const val ACTION_CONNECT = "org.amnezia.vpn.action.connect"
const val ACTION_DISABLE_KILL_SWITCH = "org.amnezia.vpn.action.disable_kill_switch"
const val ACTION_SET_KILL_SWITCH_CONFIG = "org.amnezia.vpn.action.set_kill_switch_config"

const val MSG_VPN_CONFIG = "VPN_CONFIG"
const val MSG_ERROR = "ERROR"
const val MSG_SAVE_LOGS = "SAVE_LOGS"
const val MSG_CLIENT_NAME = "CLIENT_NAME"
const val MSG_KILL_SWITCH_ENABLED = "KILL_SWITCH_ENABLED"
const val MSG_STRICT_KILL_SWITCH_ENABLED = "STRICT_KILL_SWITCH_ENABLED"
const val MSG_IS_BLOCKING = "IS_BLOCKING"
const val MSG_IS_ALWAYS_ON = "IS_ALWAYS_ON"
const val MSG_IS_LOCKDOWN = "IS_LOCKDOWN"

const val AFTER_PERMISSION_CHECK = "AFTER_PERMISSION_CHECK"
const val EXTRA_ENABLE_BLOCKING = "ENABLE_BLOCKING"
const val EXTRA_SOFT_KILL_SWITCH = "EXTRA_SOFT_KILL_SWITCH"
const val EXTRA_STRICT_KILL_SWITCH = "EXTRA_STRICT_KILL_SWITCH"

internal const val PREFS_KILL_SWITCH_ENABLED = "KILL_SWITCH_ENABLED"
internal const val PREFS_STRICT_KILL_SWITCH_ENABLED = "STRICT_KILL_SWITCH_ENABLED"
internal const val PREFS_KILL_SWITCH_INITIALIZED = "KILL_SWITCH_INITIALIZED"

private const val PREFS_CONFIG_KEY = "LAST_CONF"
private const val PREFS_SERVER_NAME = "LAST_SERVER_NAME"
private const val PREFS_SERVER_INDEX = "LAST_SERVER_INDEX"
// private const val STATISTICS_SENDING_TIMEOUT = 1000L
private const val TRAFFIC_STATS_UPDATE_TIMEOUT = 1000L
private const val DISCONNECT_TIMEOUT = 5000L
private const val STOP_SERVICE_TIMEOUT = 5000L

@SuppressLint("Registered")
open class AmneziaVpnService : VpnService() {

    private lateinit var mainScope: CoroutineScope
    private lateinit var connectionScope: CoroutineScope
    private var isServiceBound = false
    private var vpnProto: VpnProto? = null
    private var protocolState = MutableStateFlow(UNKNOWN)
    private var serverName: String? = null
    private var serverIndex: Int = -1

    private val isConnected
        get() = protocolState.value == CONNECTED

    private val isDisconnected
        get() = protocolState.value == DISCONNECTED

    private val isUnknown
        get() = protocolState.value == UNKNOWN

    private var connectionJob: Job? = null
    private var disconnectionJob: Job? = null
    private var trafficStatsUpdateJob: Job? = null
    private var stopServiceJob: Job? = null
    // private var statisticsSendingJob: Job? = null
    private lateinit var networkState: NetworkState
    private lateinit var trafficStats: TrafficStats
    private var controlReceiver: BroadcastReceiver? = null
    private var notificationStateReceiver: BroadcastReceiver? = null
    private var screenOnReceiver: BroadcastReceiver? = null
    private var screenOffReceiver: BroadcastReceiver? = null
    private val clientMessengers = ConcurrentHashMap<Messenger, IpcMessenger>()

    private val tunLock = Any()

    @Volatile
    private var blockingTunFd: ParcelFileDescriptor? = null

    @Volatile
    private var killSwitchConfig: KillSwitchConfig = KillSwitchConfig()

    @Volatile
    private var isUserInitiatedDisconnect = false

    @Volatile
    private var isRevoked = false

    @Volatile
    private var isInternalHandoffRevoke = false

    @Volatile
    private var isDestroying = false

    @Volatile
    private var activeConfigJson: JSONObject? = null

    private val isBlocking: Boolean
        get() = blockingTunFd != null

    private val hasSavedConfig: Boolean
        get() = Prefs.load<String>(PREFS_CONFIG_KEY).isNotBlank()

    private val isActivityConnected
        get() = clientMessengers.any { it.value.name == ACTIVITY_MESSENGER_NAME }

    private val connectionExceptionHandler = CoroutineExceptionHandler { _, e ->
        connectionJob?.cancel()
        connectionJob = null
        disconnectionJob?.cancel()
        disconnectionJob = null

        val shouldBlock = !isUserInitiatedDisconnect &&
            !isRevoked &&
            !isDestroying &&
            KillSwitchPolicy.shouldBlockOnUnexpectedDrop(killSwitchConfig)
        if (shouldBlock) {
            establishBlackholeTun(KillSwitchPolicy.blockModeForDrop(killSwitchConfig))
        }
        try {
            vpnProto?.protocol?.stopVpn()
        } catch (stopErr: Exception) {
            Log.w(TAG, "Error stopping protocol after failure: ${stopErr.message}")
        }
        if (!shouldBlock) {
            closeBlackholeTun()
        }

        protocolState.value = DISCONNECTED
        when (e) {
            is IllegalArgumentException,
            is VpnStartException,
            is VpnException -> onError(e.message ?: e.toString())

            is JSONException,
            is BadConfigException -> onError("VPN config format error: ${e.message}")

            is LoadLibraryException -> onError("${e.message}. Caused: ${e.cause?.message}")

            is UnknownHostException -> onError("Unknown host")

            else -> throw e
        }
    }

    private val actionMessageHandler: Handler by lazy(NONE) {
        object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                val action = msg.extractIpcMessage<Action>()
                Log.d(TAG, "Handle action: $action")
                when (action) {
                    Action.REGISTER_CLIENT -> {
                        val clientName = msg.data.getString(MSG_CLIENT_NAME)
                        val messenger = IpcMessenger(msg.replyTo, clientName)
                        clientMessengers[msg.replyTo] = messenger
                        Log.d(TAG, "Messenger client '$clientName' was registered")
                        sendKillSwitchStateTo(messenger)
                        sendOsLockdownStatusTo(messenger)
                        // if (clientName == ACTIVITY_MESSENGER_NAME && isConnected) launchSendingStatistics()
                    }

                    Action.UNREGISTER_CLIENT -> {
                        clientMessengers.remove(msg.replyTo)?.let {
                            Log.d(TAG, "Messenger client '${it.name}' was unregistered")
                            // if (it.name == ACTIVITY_MESSENGER_NAME) stopSendingStatistics()
                        }
                    }

                    Action.CONNECT -> {
                        connect(msg.data.getString(MSG_VPN_CONFIG))
                    }

                    Action.DISCONNECT -> {
                        disconnect()
                    }

                    Action.REQUEST_STATUS -> {
                        clientMessengers[msg.replyTo]?.let { clientMessenger ->
                            clientMessenger.send {
                                ServiceEvent.STATUS.packToMessage {
                                    putStatus(this@AmneziaVpnService.protocolState.value)
                                }
                            }
                            sendKillSwitchStateTo(clientMessenger)
                            sendOsLockdownStatusTo(clientMessenger)
                        }
                    }

                    Action.NOTIFICATION_PERMISSION_GRANTED -> {
                        enableNotification()
                    }

                    Action.SET_SAVE_LOGS -> {
                        Log.saveLogs = msg.data.getBoolean(MSG_SAVE_LOGS)
                    }

                    Action.SET_KILL_SWITCH_CONFIG -> {
                        val soft = msg.data.getBoolean(MSG_KILL_SWITCH_ENABLED, false)
                        val strict = msg.data.getBoolean(MSG_STRICT_KILL_SWITCH_ENABLED, false)
                        handleSetKillSwitchConfig(soft, strict)
                    }

                    Action.DISABLE_KILL_SWITCH_BLOCK -> {
                        handleDisableKillSwitchBlock()
                    }

                    Action.REQUEST_OS_LOCKDOWN_STATUS -> {
                        clientMessengers[msg.replyTo]?.let { clientMessenger ->
                            sendOsLockdownStatusTo(clientMessenger)
                        }
                        persistOsLockdownStatus()
                    }
                }
            }
        }
    }

    private val vpnServiceMessenger: Messenger by lazy(NONE) {
        Messenger(actionMessageHandler)
    }

    /**
     * Notification setup
     */
    private val foregroundServiceTypeCompat
        get() = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> FOREGROUND_SERVICE_TYPE_MANIFEST
            else -> 0
        }

    private val serviceNotification: ServiceNotification by lazy(NONE) { ServiceNotification(this) }

    /**
     * Service overloaded methods
     */
    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Create Amnezia VPN service")
        mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + connectionExceptionHandler)
        loadServerData()
        loadKillSwitchConfig()
        launchProtocolStateHandler()
        networkState = NetworkState(this, ::reconnect)
        trafficStats = TrafficStats()
        registerBroadcastReceivers()
        persistOsLockdownStatus()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        cancelPendingStopService()
        isRevoked = false
        isInternalHandoffRevoke = false
        isUserInitiatedDisconnect = false
        loadKillSwitchConfig(intent)

        val isAlwaysOnStart = intent != null && intent.action == SERVICE_INTERFACE
        val isEnableBlockingStart = intent?.getBooleanExtra(EXTRA_ENABLE_BLOCKING, false) == true

        if (isAlwaysOnStart) {
            Log.d(TAG, "Start service via Always-on")
            if (KillSwitchPolicy.shouldBlockBeforeConnect(killSwitchConfig)) {
                establishBlackholeTun(KillSwitchPolicy.blockModeForDrop(killSwitchConfig))
            }
            val savedConfig = Prefs.load<String>(PREFS_CONFIG_KEY)
            if (savedConfig.isNotBlank()) {
                connect(savedConfig)
            } else if (killSwitchConfig.strictEnabled) {
                establishBlackholeTun(BlockMode.STRICT)
                protocolState.value = DISCONNECTED
            }
        } else if (isEnableBlockingStart) {
            Log.d(TAG, "Start service in Kill Switch blocking mode")
            if (killSwitchConfig.strictEnabled) {
                if (establishBlackholeTun(BlockMode.STRICT)) {
                    serviceNotification.cancelKillSwitchRevokedAlert()
                }
            }
            if (isUnknown) {
                protocolState.value = DISCONNECTED
            }
        } else if (intent?.getBooleanExtra(AFTER_PERMISSION_CHECK, false) == true) {
            Log.d(TAG, "Start service after permission check")
            connect()
        } else {
            Log.d(TAG, "Start service")
            connect(intent?.getStringExtra(MSG_VPN_CONFIG))
        }

        ServiceCompat.startForeground(
            this, NOTIFICATION_ID,
            serviceNotification.buildNotification(
                serverName,
                vpnProto?.label,
                protocolState.value,
                isBlocking,
                hasSavedConfig
            ),
            foregroundServiceTypeCompat
        )
        persistOsLockdownStatus()
        broadcastOsLockdownStatus()
        return START_REDELIVER_INTENT
    }

    override fun onBind(intent: Intent?): IBinder? {
        Log.d(TAG, "onBind by $intent")
        if (intent?.action == SERVICE_INTERFACE) return super.onBind(intent)
        cancelPendingStopService()
        isServiceBound = true
        return vpnServiceMessenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.d(TAG, "onUnbind by $intent")
        if (intent?.action != SERVICE_INTERFACE) {
            if (clientMessengers.isEmpty()) {
                isServiceBound = false
                if (!KillSwitchPolicy.shouldKeepServiceAlive(protocolState.value, isBlocking, isServiceBound)) {
                    stopService()
                }
            }
        }
        return true
    }

    override fun onRebind(intent: Intent?) {
        Log.d(TAG, "onRebind by $intent")
        if (intent?.action != SERVICE_INTERFACE) {
            cancelPendingStopService()
            isServiceBound = true
        }
        super.onRebind(intent)
    }

    override fun onRevoke() {
        Log.d(TAG, "onRevoke")
        // Calls to onRevoke() method may not happen on the main thread of the process
        mainScope.launch {
            handleRevoke()
        }
    }

    override fun onDestroy() {
        Log.d(TAG, "Destroy service")
        isDestroying = true
        cancelPendingStopService()
        unregisterBroadcastReceivers()
        runBlocking {
            disconnect(forceUnblock = true)
            disconnectionJob?.join()
        }
        closeBlackholeTun()
        connectionScope.cancel()
        mainScope.cancel()
        super.onDestroy()
    }

    private fun cancelPendingStopService() {
        stopServiceJob?.cancel()
        stopServiceJob = null
    }

    private fun stopService() {
        Log.d(TAG, "Stop service")
        cancelPendingStopService()
        // the coroutine below will be canceled during the onDestroy call
        stopServiceJob = mainScope.launch {
            delay(STOP_SERVICE_TIMEOUT)
            if (!KillSwitchPolicy.shouldKeepServiceAlive(protocolState.value, isBlocking, isServiceBound)) {
                Log.w(TAG, "Stop service timeout, kill process")
                Process.killProcess(Process.myPid())
            }
        }
        stopSelf()
    }

    private fun registerBroadcastReceivers() {
        Log.d(TAG, "Register broadcast receivers")
        controlReceiver = registerBroadcastReceiver(
            arrayOf(
                ACTION_CONNECT,
                ACTION_DISCONNECT,
                ACTION_DISABLE_KILL_SWITCH,
                ACTION_SET_KILL_SWITCH_CONFIG
            ),
            ContextCompat.RECEIVER_NOT_EXPORTED
        ) {
            it?.action?.let { action ->
                Log.v(TAG, "Broadcast request received: $action")
                when (action) {
                    ACTION_CONNECT -> connect()
                    ACTION_DISCONNECT -> disconnect()
                    ACTION_DISABLE_KILL_SWITCH -> handleDisableKillSwitchBlock()
                    ACTION_SET_KILL_SWITCH_CONFIG -> {
                        val soft = it.getBooleanExtra(EXTRA_SOFT_KILL_SWITCH, killSwitchConfig.softEnabled)
                        val strict = it.getBooleanExtra(EXTRA_STRICT_KILL_SWITCH, killSwitchConfig.strictEnabled)
                        handleSetKillSwitchConfig(soft, strict)
                    }
                    else -> Log.w(TAG, "Unknown action received: $action")
                }
            }
        }

        notificationStateReceiver = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            registerBroadcastReceiver(
                arrayOf(
                    NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED,
                    NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED
                )
            ) {
                val state = it?.getBooleanExtra(NotificationManager.EXTRA_BLOCKED_STATE, false)
                Log.v(TAG, "Notification state changed: ${it?.action}, blocked = $state")
                if (state == false) {
                    enableNotification()
                } else {
                    disableNotification()
                }
            }
        } else null

        registerScreenStateBroadcastReceivers()
    }

    private fun registerScreenStateBroadcastReceivers() {
        if (serviceNotification.isNotificationEnabled()) {
            Log.d(TAG, "Register screen state broadcast receivers")
            screenOnReceiver = registerBroadcastReceiver(Intent.ACTION_SCREEN_ON) {
                if (isConnected && serviceNotification.isNotificationEnabled()) startTrafficStatsUpdateJob()
            }

            screenOffReceiver = registerBroadcastReceiver(Intent.ACTION_SCREEN_OFF) {
                stopTrafficStatsUpdateJob()
            }
        }
    }

    private fun unregisterScreenStateBroadcastReceivers() {
        Log.d(TAG, "Unregister screen state broadcast receivers")
        unregisterBroadcastReceiver(screenOnReceiver)
        unregisterBroadcastReceiver(screenOffReceiver)
        screenOnReceiver = null
        screenOffReceiver = null
    }

    private fun unregisterBroadcastReceivers() {
        Log.d(TAG, "Unregister broadcast receivers")
        unregisterBroadcastReceiver(controlReceiver)
        unregisterBroadcastReceiver(notificationStateReceiver)
        unregisterScreenStateBroadcastReceivers()
        controlReceiver = null
        notificationStateReceiver = null
    }

    /**
     * Methods responsible for processing VPN connection
     */
    private fun launchProtocolStateHandler() {
        mainScope.launch {
            // drop first default UNKNOWN state
            protocolState.drop(1).collect { state ->
                Log.d(TAG, "Protocol state changed: $state (isBlocking=$isBlocking)")

                if (state == DISCONNECTED &&
                    !isUserInitiatedDisconnect &&
                    !isRevoked &&
                    !isDestroying &&
                    !isBlocking &&
                    KillSwitchPolicy.shouldBlockOnUnexpectedDrop(killSwitchConfig)
                ) {
                    establishBlackholeTun(KillSwitchPolicy.blockModeForDrop(killSwitchConfig))
                }

                updateNotificationNow(state)

                clientMessengers.send {
                    ServiceEvent.STATUS_CHANGED.packToMessage {
                        putStatus(state)
                    }
                }

                if (!isInternalHandoffRevoke) {
                    val clearHandoff = state == CONNECTED
                    val alwaysOn = isOsAlwaysOnCompat()
                    val lockdown = isOsLockdownCompat()
                    VpnStateStore.store { current ->
                        current.copy(
                            protocolState = state,
                            serverName = serverName,
                            serverIndex = serverIndex,
                            vpnProto = vpnProto ?: current.vpnProto,
                            isBlocking = isBlocking,
                            isOsAlwaysOn = alwaysOn,
                            isOsLockdown = lockdown,
                            hasOsLockdownStatus = true,
                            handoffTargetService = if (clearHandoff) null else current.handoffTargetService,
                            softKillSwitchEnabled = killSwitchConfig.softEnabled,
                            strictKillSwitchEnabled = killSwitchConfig.strictEnabled,
                            killSwitchInitialized = true
                        )
                    }
                }

                when (state) {
                    CONNECTED -> {
                        serviceNotification.cancelKillSwitchRevokedAlert()
                        networkState.bindNetworkListener()
                        launchTrafficStatsUpdate()
                        broadcastOsLockdownStatus()
                    }

                    DISCONNECTED -> {
                        networkState.unbindNetworkListener()
                        stopTrafficStatsUpdateJob()
                        if (!KillSwitchPolicy.shouldKeepServiceAlive(state, isBlocking, isServiceBound)) {
                            stopService()
                        }
                    }

                    DISCONNECTING -> {
                        networkState.unbindNetworkListener()
                        stopTrafficStatsUpdateJob()
                    }

                    RECONNECTING -> {
                        stopTrafficStatsUpdateJob()
                    }

                    CONNECTING, UNKNOWN -> {}
                }
            }
        }
    }

/*  @MainThread
    private fun launchSendingStatistics() {
        if (isServiceBound && isConnected) {
            statisticsSendingJob = mainScope.launch {
                while (true) {
                    clientMessenger.send {
                        ServiceEvent.STATISTICS_UPDATE.packToMessage {
                            putStatistics(protocol?.statistics ?: Statistics.EMPTY_STATISTICS)
                        }
                    }
                    delay(STATISTICS_SENDING_TIMEOUT)
                }
            }
        }
    }

    @MainThread
    private fun stopSendingStatistics() {
        statisticsSendingJob?.cancel()
    } */

    @MainThread
    private fun enableNotification() {
        registerScreenStateBroadcastReceivers()
        updateNotificationNow(protocolState.value)
        launchTrafficStatsUpdate()
    }

    @MainThread
    private fun disableNotification() {
        unregisterScreenStateBroadcastReceivers()
        stopTrafficStatsUpdateJob()
    }

    @MainThread
    private fun launchTrafficStatsUpdate() {
        stopTrafficStatsUpdateJob()
        if (isConnected &&
            serviceNotification.isNotificationEnabled() &&
            getSystemService<PowerManager>()?.isInteractive != false
        ) {
            Log.v(TAG, "Launch traffic stats update")
            trafficStats.reset()
            startTrafficStatsUpdateJob()
        }
    }

    @MainThread
    private fun startTrafficStatsUpdateJob() {
        if (trafficStatsUpdateJob == null && trafficStats.isSupported()) {
            Log.d(TAG, "Start traffic stats update")
            trafficStatsUpdateJob = mainScope.launch {
                while (true) {
                    trafficStats.getSpeed().let { speed ->
                        if (isConnected) {
                            serviceNotification.updateSpeed(speed)
                        }
                    }
                    delay(TRAFFIC_STATS_UPDATE_TIMEOUT)
                }
            }
        }
    }

    @MainThread
    private fun stopTrafficStatsUpdateJob() {
        Log.d(TAG, "Stop traffic stats update")
        trafficStatsUpdateJob?.cancel()
        trafficStatsUpdateJob = null
    }

    @MainThread
    private fun connect(vpnConfig: String? = null) {
        if (vpnConfig == null) {
            connectToVpn(Prefs.load(PREFS_CONFIG_KEY))
        } else {
            Prefs.save(PREFS_CONFIG_KEY, vpnConfig)
            connectToVpn(vpnConfig)
        }
    }

    @MainThread
    private fun connectToVpn(vpnConfig: String) {
        if (isConnected || protocolState.value == CONNECTING) return

        Log.d(TAG, "Start VPN connection")
        cancelPendingStopService()
        isUserInitiatedDisconnect = false
        isRevoked = false
        isInternalHandoffRevoke = false
        serviceNotification.cancelKillSwitchRevokedAlert()

        val config = parseConfigToJson(vpnConfig)
        saveServerData(config)
        activeConfigJson = config
        if (config == null) {
            onError("Invalid VPN config")
            protocolState.value = DISCONNECTED
            return
        }

        updateKillSwitchConfigFromJson(config)

        try {
            vpnProto = VpnProto.get(config.getString("protocol"))
        } catch (e: Exception) {
            onError("Invalid VPN config: ${e.message}")
            protocolState.value = DISCONNECTED
            return
        }

        protocolState.value = CONNECTING

        if (!checkPermission()) {
            protocolState.value = DISCONNECTED
            return
        }

        if (KillSwitchPolicy.shouldBlockBeforeConnect(killSwitchConfig) && !isBlocking) {
            establishBlackholeTun(KillSwitchPolicy.blockModeForDrop(killSwitchConfig))
        }

        connectionJob = connectionScope.launch {
            disconnectionJob?.join()
            disconnectionJob = null

            vpnProto?.protocol?.let { protocol ->
                protocol.initialize(
                    context = applicationContext,
                    state = protocolState,
                    onError = ::onError,
                    establishTun = ::establishProtocolTun,
                    onBeforeTeardown = ::onBeforeProtocolTeardown
                )
                protocol.startVpn(config, Builder(), ::protect)
            }
        }
    }

    @MainThread
    private fun disconnect(forceUnblock: Boolean = false) {
        if (isUnknown || isDisconnected || protocolState.value == DISCONNECTING) {
            if (forceUnblock && isBlocking) {
                closeBlackholeTun()
            }
            return
        }

        Log.d(TAG, "Stop VPN connection (forceUnblock=$forceUnblock)")
        isUserInitiatedDisconnect = true
        protocolState.value = DISCONNECTING

        disconnectionJob = connectionScope.launch {
            connectionJob?.cancelAndJoin()
            connectionJob = null

            val shouldBlockAfterDisconnect = !forceUnblock &&
                !isRevoked &&
                !isDestroying &&
                KillSwitchPolicy.shouldBlockOnUserDisconnect(killSwitchConfig)

            if (shouldBlockAfterDisconnect) {
                // Zero-gap atomic swap: establish blackhole TUN BEFORE stopping protocol TUN.
                establishBlackholeTun(KillSwitchPolicy.blockModeForUserDisconnect())
                vpnProto?.protocol?.stopVpn()
            } else {
                vpnProto?.protocol?.stopVpn()
                closeBlackholeTun()
            }

            try {
                withTimeout(DISCONNECT_TIMEOUT) {
                    // waiting for disconnect state
                    protocolState.first { it == DISCONNECTED }
                }
            } catch (e: TimeoutCancellationException) {
                Log.w(TAG, "Disconnect timeout")
                protocolState.value = DISCONNECTED
                if (!KillSwitchPolicy.shouldKeepServiceAlive(DISCONNECTED, isBlocking, isServiceBound)) {
                    stopService()
                }
            }
        }
    }

    @MainThread
    private fun reconnect() {
        if (!isConnected) return

        Log.d(TAG, "Reconnect VPN")

        protocolState.value = RECONNECTING

        connectionJob = connectionScope.launch {
            vpnProto?.protocol?.reconnectVpn(Builder(), ::protect)
        }
    }

    /**
     * Kill Switch management & atomic TUN handover
     */
    private fun isOsAlwaysOnCompat(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isAlwaysOn

    private fun isOsLockdownCompat(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isLockdownEnabled

    private fun loadKillSwitchConfig(intent: Intent? = null) {
        val storedState = runBlocking { VpnStateStore.getVpnState() }
        val baseSoft = if (storedState.killSwitchInitialized) {
            storedState.softKillSwitchEnabled
        } else {
            Prefs.load(PREFS_KILL_SWITCH_ENABLED)
        }
        val baseStrict = if (storedState.killSwitchInitialized) {
            storedState.strictKillSwitchEnabled
        } else {
            Prefs.load(PREFS_STRICT_KILL_SWITCH_ENABLED)
        }
        val soft = if (intent?.hasExtra(EXTRA_SOFT_KILL_SWITCH) == true) {
            intent.getBooleanExtra(EXTRA_SOFT_KILL_SWITCH, baseSoft)
        } else {
            baseSoft
        }
        val strict = if (intent?.hasExtra(EXTRA_STRICT_KILL_SWITCH) == true) {
            intent.getBooleanExtra(EXTRA_STRICT_KILL_SWITCH, baseStrict)
        } else {
            baseStrict
        }
        killSwitchConfig = KillSwitchConfig(softEnabled = soft, strictEnabled = strict)
        if (intent?.hasExtra(EXTRA_SOFT_KILL_SWITCH) == true ||
            intent?.hasExtra(EXTRA_STRICT_KILL_SWITCH) == true
        ) {
            saveKillSwitchConfigPrefs(killSwitchConfig)
        }
    }

    private fun updateKillSwitchConfigFromJson(config: JSONObject) {
        if (!config.has("killSwitchOption") && !config.has("strictKillSwitchOption")) return
        val soft = readConfigBoolean(config, "killSwitchOption", killSwitchConfig.softEnabled)
        val strict = readConfigBoolean(config, "strictKillSwitchOption", killSwitchConfig.strictEnabled)
        killSwitchConfig = KillSwitchConfig(softEnabled = soft, strictEnabled = strict)
        saveKillSwitchConfigPrefs(killSwitchConfig)
    }

    private fun readConfigBoolean(config: JSONObject, key: String, fallback: Boolean): Boolean {
        if (!config.has(key)) return fallback
        return when (val raw = config.opt(key)) {
            is Boolean -> raw
            is String -> raw.equals("true", ignoreCase = true)
            is Number -> raw.toInt() != 0
            else -> fallback
        }
    }

    private fun saveKillSwitchConfigPrefs(config: KillSwitchConfig) {
        Prefs.save(PREFS_KILL_SWITCH_ENABLED, config.softEnabled)
        Prefs.save(PREFS_STRICT_KILL_SWITCH_ENABLED, config.strictEnabled)
        Prefs.save(PREFS_KILL_SWITCH_INITIALIZED, true)
    }

    @MainThread
    private fun handleSetKillSwitchConfig(softEnabled: Boolean, strictEnabled: Boolean) {
        val previous = killSwitchConfig
        val updated = KillSwitchConfig(softEnabled = softEnabled, strictEnabled = strictEnabled)
        killSwitchConfig = updated
        saveKillSwitchConfigPrefs(updated)

        val shouldBlock = KillSwitchPolicy.shouldBlockAfterConfigChange(
            previous = previous,
            updated = updated,
            protocolState = protocolState.value,
            isCurrentlyBlocking = isBlocking
        )

        if (shouldBlock) {
            cancelPendingStopService()
            val mode = if (updated.strictEnabled) BlockMode.STRICT else BlockMode.SOFT
            val established = establishBlackholeTun(mode)
            if (established) {
                serviceNotification.cancelKillSwitchRevokedAlert()
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    serviceNotification.buildNotification(
                        serverName,
                        vpnProto?.label,
                        protocolState.value,
                        isBlocking = true,
                        hasSavedConfig = hasSavedConfig
                    ),
                    foregroundServiceTypeCompat
                )
            } else if (updated.strictEnabled) {
                Log.w(TAG, "Failed to establish Strict Kill Switch blackhole TUN; reverting strictEnabled to false")
                killSwitchConfig = updated.copy(strictEnabled = false)
                saveKillSwitchConfigPrefs(killSwitchConfig)
            }
        } else {
            closeBlackholeTun()
            if (!KillSwitchPolicy.shouldKeepServiceAlive(protocolState.value, isBlocking, isServiceBound)) {
                stopService()
            }
        }

        notifyKillSwitchStateChanged()
    }

    @MainThread
    private fun handleDisableKillSwitchBlock() {
        Log.i(TAG, "Disabling Kill Switch traffic block")
        val updated = killSwitchConfig.copy(strictEnabled = false)
        killSwitchConfig = updated
        saveKillSwitchConfigPrefs(updated)
        closeBlackholeTun()
        notifyKillSwitchStateChanged()
        if (!KillSwitchPolicy.shouldKeepServiceAlive(protocolState.value, isBlocking, isServiceBound)) {
            stopService()
        }
    }

    @MainThread
    private suspend fun handleRevoke() {
        val currentStoreState = VpnStateStore.getVpnState()
        val handoffTarget = currentStoreState.handoffTargetService
        val isInternalHandoff = handoffTarget != null && handoffTarget != this::class.java.name
        val wasProtected = (isConnected || protocolState.value == CONNECTING || protocolState.value == RECONNECTING || isBlocking) &&
            killSwitchConfig.effectiveSoftEnabled

        Log.w(TAG, "VPN revoked (isInternalHandoff=$isInternalHandoff, wasProtected=$wasProtected)")
        isRevoked = true
        isInternalHandoffRevoke = isInternalHandoff
        closeBlackholeTun()

        if (!isUnknown && !isDisconnected && protocolState.value != DISCONNECTING) {
            disconnect(forceUnblock = true)
        } else {
            protocolState.value = DISCONNECTED
        }

        if (isInternalHandoff) {
            // Consume handoff marker once handled so stale values cannot mask future external revokes.
            VpnStateStore.store { current ->
                if (current.handoffTargetService == handoffTarget) {
                    current.copy(handoffTargetService = null)
                } else {
                    current
                }
            }
        } else {
            VpnStateStore.store { current ->
                current.copy(
                    protocolState = DISCONNECTED,
                    isBlocking = false,
                    handoffTargetService = null
                )
            }
            if (wasProtected) {
                clientMessengers.send(ServiceEvent.KILL_SWITCH_REVOKED)
                serviceNotification.showKillSwitchRevokedAlert()
            }
        }

        if (!isServiceBound) {
            stopService()
        }
    }

    private fun establishProtocolTun(vpnBuilder: Builder): ParcelFileDescriptor? {
        var closedBlocking = false
        val newFd = synchronized(tunLock) {
            val establishedFd = vpnBuilder.establish()
            if (establishedFd != null) {
                val oldBlocking = blockingTunFd
                blockingTunFd = null
                closeFdQuietly(oldBlocking)
                if (oldBlocking != null) {
                    closedBlocking = true
                    Log.d(TAG, "Atomic swap complete: closed blackhole TUN after protocol TUN establish")
                }
            }
            establishedFd
        }
        if (closedBlocking) {
            notifyKillSwitchStateChanged()
        }
        return newFd
    }

    private fun onBeforeProtocolTeardown() {
        if (isRevoked || isDestroying) return
        if (isUserInitiatedDisconnect) {
            if (KillSwitchPolicy.shouldBlockOnUserDisconnect(killSwitchConfig)) {
                establishBlackholeTun(KillSwitchPolicy.blockModeForUserDisconnect())
            }
        } else if (KillSwitchPolicy.shouldBlockOnUnexpectedDrop(killSwitchConfig)) {
            establishBlackholeTun(KillSwitchPolicy.blockModeForDrop(killSwitchConfig))
        }
    }

    private fun establishBlackholeTun(mode: BlockMode): Boolean {
        val established = synchronized(tunLock) {
            if (prepare(applicationContext) != null) {
                Log.w(TAG, "Cannot establish blackhole TUN: VPN permission not granted")
                return@synchronized false
            }

            val splitInput = if (mode == BlockMode.SOFT) {
                extractSplitTunnelInput(activeConfigJson ?: parseConfigToJson(Prefs.load(PREFS_CONFIG_KEY)))
            } else {
                BlackholeSplitTunnelInput()
            }

            val plan = KillSwitchPolicy.buildBlackholeTunPlan(
                mode = mode,
                splitTunnel = splitInput,
                selfPackageName = applicationContext.packageName,
                isOsLockdown = isOsLockdownCompat(),
                sdkInt = Build.VERSION.SDK_INT,
                isSamsung = Build.BRAND == "samsung"
            )

            val builder = Builder()
            applyBlackholePlan(builder, plan)

            val newFd = try {
                builder.establish()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to establish blackhole TUN: $e")
                null
            }
            if (newFd == null) {
                Log.w(TAG, "Blackhole Builder.establish() returned null")
                return@synchronized false
            }

            val oldFd = blockingTunFd
            blockingTunFd = newFd
            closeFdQuietly(oldFd)
            Log.i(TAG, "Blackhole TUN established (mode=$mode)")
            true
        }

        if (established) {
            notifyKillSwitchStateChanged()
        }
        return established
    }

    private fun closeBlackholeTun() {
        val closed = synchronized(tunLock) {
            val oldFd = blockingTunFd
            blockingTunFd = null
            if (oldFd != null) {
                closeFdQuietly(oldFd)
                true
            } else {
                false
            }
        }
        if (closed) {
            Log.i(TAG, "Blackhole TUN closed")
            notifyKillSwitchStateChanged()
        }
    }

    private fun applyBlackholePlan(builder: Builder, plan: BlackholeTunPlan) {
        builder.setSession(VPN_SESSION_NAME)
        builder.addAddress(plan.ipv4Address.address, plan.ipv4Address.mask)
        builder.addAddress(plan.ipv6Address.address, plan.ipv6Address.mask)
        builder.addDnsServer(plan.dnsServer)
        if (plan.addSamsungDnsRoute) {
            builder.addRoute(plan.dnsServer, 32)
        }

        for (route in plan.routes) {
            if (route.include) {
                builder.addRoute(route.network.address, route.network.mask)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                excludeRouteCompat(builder, route.network)
            }
        }

        for (pkg in plan.allowedApplications) {
            try {
                builder.addAllowedApplication(pkg)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to addAllowedApplication($pkg) on blackhole TUN: ${e.message}")
            }
        }
        for (pkg in plan.disallowedApplications) {
            try {
                builder.addDisallowedApplication(pkg)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to addDisallowedApplication($pkg) on blackhole TUN: ${e.message}")
            }
        }

        builder.setMtu(plan.mtu)
        builder.setBlocking(false)
        builder.setUnderlyingNetworks(null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        // Intentionally do NOT call allowBypass() so apps cannot escape via bindProcessToNetwork().
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun excludeRouteCompat(builder: Builder, network: InetNetwork) {
        builder.excludeRoute(IpPrefix(network.address, network.mask))
    }

    private fun extractSplitTunnelInput(config: JSONObject?): BlackholeSplitTunnelInput {
        if (config == null) return BlackholeSplitTunnelInput()
        val siteMode = SplitTunnelMode.fromInt(config.optInt("splitTunnelType", 0))
        val sites = mutableListOf<InetNetwork>()
        if (siteMode != SplitTunnelMode.DISABLE) {
            val arr = config.optJSONArray("splitTunnelSites")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    try {
                        sites += InetNetwork.parse(arr.getString(i))
                    } catch (e: Exception) {
                        Log.w(TAG, "Skipping invalid splitTunnelSite: ${e.message}")
                    }
                }
            }
        }
        val appMode = SplitTunnelMode.fromInt(config.optInt("appSplitTunnelType", 0))
        val apps = mutableListOf<String>()
        if (appMode != SplitTunnelMode.DISABLE) {
            val arr = config.optJSONArray("splitTunnelApps")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optString(i)?.takeIf { it.isNotBlank() }?.let { apps += it }
                }
            }
        }
        return BlackholeSplitTunnelInput(
            siteMode = siteMode,
            sites = sites,
            appMode = appMode,
            apps = apps
        )
    }

    private fun closeFdQuietly(pfd: ParcelFileDescriptor?) {
        if (pfd == null) return
        try {
            pfd.close()
        } catch (e: IOException) {
            Log.w(TAG, "Failed to close TUN fd: ${e.message}")
        }
    }

    private fun updateNotificationNow(state: org.amnezia.vpn.protocol.ProtocolState) {
        serviceNotification.updateNotification(
            serverName,
            vpnProto?.label,
            state,
            isBlocking,
            hasSavedConfig
        )
    }

    private fun notifyKillSwitchStateChanged() {
        if (isDestroying || isInternalHandoffRevoke) return
        mainScope.launch {
            val blocking = isBlocking
            val cfg = killSwitchConfig
            updateNotificationNow(protocolState.value)
            clientMessengers.send {
                ServiceEvent.KILL_SWITCH_STATE_CHANGED.packToMessage {
                    putBoolean(MSG_IS_BLOCKING, blocking)
                    putBoolean(MSG_KILL_SWITCH_ENABLED, cfg.softEnabled)
                    putBoolean(MSG_STRICT_KILL_SWITCH_ENABLED, cfg.strictEnabled)
                }
            }
            VpnStateStore.store { current ->
                current.copy(
                    isBlocking = blocking,
                    softKillSwitchEnabled = cfg.softEnabled,
                    strictKillSwitchEnabled = cfg.strictEnabled,
                    killSwitchInitialized = true
                )
            }
        }
    }

    private fun sendKillSwitchStateTo(clientMessenger: IpcMessenger) {
        val blocking = isBlocking
        val cfg = killSwitchConfig
        clientMessenger.send {
            ServiceEvent.KILL_SWITCH_STATE_CHANGED.packToMessage {
                putBoolean(MSG_IS_BLOCKING, blocking)
                putBoolean(MSG_KILL_SWITCH_ENABLED, cfg.softEnabled)
                putBoolean(MSG_STRICT_KILL_SWITCH_ENABLED, cfg.strictEnabled)
            }
        }
    }

    private fun sendOsLockdownStatusTo(clientMessenger: IpcMessenger) {
        val alwaysOn = isOsAlwaysOnCompat()
        val lockdown = isOsLockdownCompat()
        clientMessenger.send {
            ServiceEvent.OS_LOCKDOWN_STATUS.packToMessage {
                putBoolean(MSG_IS_ALWAYS_ON, alwaysOn)
                putBoolean(MSG_IS_LOCKDOWN, lockdown)
            }
        }
    }

    private fun broadcastOsLockdownStatus() {
        val alwaysOn = isOsAlwaysOnCompat()
        val lockdown = isOsLockdownCompat()
        clientMessengers.send {
            ServiceEvent.OS_LOCKDOWN_STATUS.packToMessage {
                putBoolean(MSG_IS_ALWAYS_ON, alwaysOn)
                putBoolean(MSG_IS_LOCKDOWN, lockdown)
            }
        }
    }

    private fun persistOsLockdownStatus() {
        val alwaysOn = isOsAlwaysOnCompat()
        val lockdown = isOsLockdownCompat()
        mainScope.launch {
            VpnStateStore.store { current ->
                current.copy(
                    isOsAlwaysOn = alwaysOn,
                    isOsLockdown = lockdown,
                    hasOsLockdownStatus = true
                )
            }
        }
    }

    /**
     * Utils methods
     */
    private fun onError(msg: String) {
        Log.e(TAG, msg)
        mainScope.launch {
            clientMessengers.send {
                ServiceEvent.ERROR.packToMessage {
                    putString(MSG_ERROR, msg)
                }
            }
        }
    }

    private fun parseConfigToJson(vpnConfig: String): JSONObject? =
        if (vpnConfig.isBlank()) {
            null
        } else {
            try {
                JSONObject(vpnConfig)
            } catch (e: JSONException) {
                onError("Invalid VPN config json format: ${e.message}")
                null
            }
        }

    private fun saveServerData(config: JSONObject?) {
        serverName = config?.opt("description") as String?
        serverIndex = config?.opt("serverIndex") as Int? ?: -1
        Log.d(TAG, "Save server data: ($serverIndex, $serverName)")
        Prefs.save(PREFS_SERVER_NAME, serverName)
        Prefs.save(PREFS_SERVER_INDEX, serverIndex)
    }

    private fun loadServerData() {
        serverName = Prefs.load<String>(PREFS_SERVER_NAME).ifBlank { null }
        if (serverName != null) serverIndex = Prefs.load(PREFS_SERVER_INDEX)
        Log.d(TAG, "Load server data: ($serverIndex, $serverName)")
    }

    private fun checkPermission(): Boolean =
        if (prepare(applicationContext) != null) {
            Intent(this, VpnRequestActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_PROTOCOL, vpnProto)
            }.also {
                startActivity(it)
            }
            false
        } else {
            true
        }

    companion object {
        fun isRunning(context: Context, processName: String): Boolean =
            context.getSystemService<ActivityManager>()!!.runningAppProcesses.any {
                it.processName == processName && it.importance <= IMPORTANCE_FOREGROUND_SERVICE
            }
    }
}
