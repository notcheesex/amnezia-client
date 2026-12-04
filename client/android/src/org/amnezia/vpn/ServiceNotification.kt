package org.amnezia.vpn

import android.Manifest.permission
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationChannelCompat.Builder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.Action
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.amnezia.vpn.protocol.ProtocolState
import org.amnezia.vpn.protocol.ProtocolState.CONNECTED
import org.amnezia.vpn.protocol.ProtocolState.CONNECTING
import org.amnezia.vpn.protocol.ProtocolState.DISCONNECTED
import org.amnezia.vpn.protocol.ProtocolState.RECONNECTING
import org.amnezia.vpn.protocol.ProtocolState.UNKNOWN
import org.amnezia.vpn.util.Log
import org.amnezia.vpn.util.net.TrafficStats.TrafficData

private const val TAG = "ServiceNotification"

private const val OLD_NOTIFICATION_CHANNEL_ID: String = "org.amnezia.vpn.notification"
private const val NOTIFICATION_CHANNEL_ID: String = "org.amnezia.vpn.notifications"
private const val ALERT_NOTIFICATION_CHANNEL_ID: String = "org.amnezia.vpn.alerts"
const val NOTIFICATION_ID = 1337
private const val REVOKED_NOTIFICATION_ID = 1338

private const val GET_ACTIVITY_REQUEST_CODE = 0
private const val CONNECT_REQUEST_CODE = 1
private const val DISCONNECT_REQUEST_CODE = 2
private const val DISABLE_KILL_SWITCH_REQUEST_CODE = 3

class ServiceNotification(private val context: Context) {

    private val upDownSymbols = when (Build.BRAND) {
        "Infinix" -> '˅' to '˄'
        else -> '↓' to '↑'
    }

    private val notificationManager = NotificationManagerCompat.from(context)

    private val notificationBuilder = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
        .setShowWhen(false)
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setContentIntent(
            PendingIntent.getActivity(
                context,
                GET_ACTIVITY_REQUEST_CODE,
                Intent(context, AmneziaActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )

    private val zeroSpeed: String = with(TrafficData.ZERO) {
        formatSpeedString(rxString, txString)
    }

    fun buildNotification(
        serverName: String?,
        protocol: String?,
        state: ProtocolState,
        isBlocking: Boolean = false,
        hasSavedConfig: Boolean = false
    ): Notification {
        val speedString = if (!isBlocking && state == CONNECTED) zeroSpeed else null
        val title = if (isBlocking) {
            context.getString(R.string.killSwitchNotificationTitle)
        } else {
            (serverName ?: "AmneziaVPN") + (protocol?.let { " $it" } ?: "")
        }
        val text = if (isBlocking) {
            if (state == CONNECTING || state == RECONNECTING) {
                context.getString(R.string.killSwitchReconnecting)
            } else {
                context.getString(R.string.killSwitchTrafficBlocked)
            }
        } else {
            context.getString(state)
        }

        Log.v(TAG, "Build notification: $serverName, $state, isBlocking=$isBlocking")

        return notificationBuilder
            .setSmallIcon(R.drawable.ic_amnezia_round)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(speedString)
            .setWhen(System.currentTimeMillis())
            .clearActions()
            .apply {
                if (isBlocking) {
                    if (hasSavedConfig && (state == DISCONNECTED || state == UNKNOWN)) {
                        addAction(
                            Action(
                                0,
                                context.getString(R.string.killSwitchReconnect),
                                PendingIntent.getBroadcast(
                                    context,
                                    CONNECT_REQUEST_CODE,
                                    Intent(ACTION_CONNECT).apply {
                                        setPackage(context.packageName)
                                    },
                                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                                )
                            )
                        )
                    }
                    addAction(
                        Action(
                            0,
                            context.getString(R.string.killSwitchUnblock),
                            PendingIntent.getBroadcast(
                                context,
                                DISABLE_KILL_SWITCH_REQUEST_CODE,
                                Intent(ACTION_DISABLE_KILL_SWITCH).apply {
                                    setPackage(context.packageName)
                                },
                                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                            )
                        )
                    )
                } else {
                    getAction(state)?.let {
                        addAction(it)
                    }
                }
            }
            .build()
    }

    private fun buildNotification(speed: TrafficData): Notification =
        notificationBuilder
            .setWhen(System.currentTimeMillis())
            .setSubText(getSpeedString(speed))
            .build()

    fun isNotificationEnabled(): Boolean {
        if (!context.isNotificationPermissionGranted()) return false
        if (!notificationManager.areNotificationsEnabled()) return false
        return notificationManager.getNotificationChannel(NOTIFICATION_CHANNEL_ID)?.let {
            it.importance != NotificationManager.IMPORTANCE_NONE
        } ?: true
    }

    @SuppressLint("MissingPermission")
    fun updateNotification(
        serverName: String?,
        protocol: String?,
        state: ProtocolState,
        isBlocking: Boolean = false,
        hasSavedConfig: Boolean = false
    ) {
        if (context.isNotificationPermissionGranted()) {
            Log.v(TAG, "Update notification: $serverName, $state, isBlocking=$isBlocking")
            notificationManager.notify(
                NOTIFICATION_ID,
                buildNotification(serverName, protocol, state, isBlocking, hasSavedConfig)
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun showKillSwitchRevokedAlert() {
        if (!context.isNotificationPermissionGranted()) return
        val alertNotification = NotificationCompat.Builder(context, ALERT_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_amnezia_round)
            .setContentTitle(context.getString(R.string.killSwitchRevokedTitle))
            .setContentText(context.getString(R.string.killSwitchRevokedMessage))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(context.getString(R.string.killSwitchRevokedMessage))
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setOngoing(false)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    GET_ACTIVITY_REQUEST_CODE,
                    Intent(context, AmneziaActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()
        notificationManager.notify(REVOKED_NOTIFICATION_ID, alertNotification)
    }

    fun cancelKillSwitchRevokedAlert() {
        notificationManager.cancel(REVOKED_NOTIFICATION_ID)
    }

    @SuppressLint("MissingPermission")
    fun updateSpeed(speed: TrafficData) {
        if (context.isNotificationPermissionGranted()) {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(speed))
        }
    }

    private fun getSpeedString(traffic: TrafficData) =
        if (traffic == TrafficData.ZERO) zeroSpeed
        else formatSpeedString(traffic.rxString, traffic.txString)

    private fun formatSpeedString(rx: String, tx: String) = with(upDownSymbols) { "$first $rx  $second $tx" }

    private fun getAction(state: ProtocolState): Action? {
        return when (state) {
            CONNECTED -> {
                Action(
                    0, context.getString(R.string.disconnect),
                    PendingIntent.getBroadcast(
                        context,
                        DISCONNECT_REQUEST_CODE,
                        Intent(ACTION_DISCONNECT).apply {
                            setPackage(context.packageName)
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
            }

            DISCONNECTED -> {
                Action(
                    0, context.getString(R.string.connect),
                    PendingIntent.getBroadcast(
                        context,
                        CONNECT_REQUEST_CODE,
                        Intent(ACTION_CONNECT).apply {
                            setPackage(context.packageName)
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
            }

            else -> null
        }
    }

    companion object {
        fun createNotificationChannel(context: Context) {
            with(NotificationManagerCompat.from(context)) {
                deleteNotificationChannel(OLD_NOTIFICATION_CHANNEL_ID)
                createNotificationChannel(
                    Builder(NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                        .setShowBadge(false)
                        .setSound(null, null)
                        .setVibrationEnabled(false)
                        .setLightsEnabled(false)
                        .setName("AmneziaVPN")
                        .setDescription(context.resources.getString(R.string.notificationChannelDescription))
                        .build()
                )
                createNotificationChannel(
                    Builder(ALERT_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                        .setShowBadge(true)
                        .setName(context.resources.getString(R.string.alertNotificationChannelName))
                        .setDescription(context.resources.getString(R.string.alertNotificationChannelDescription))
                        .build()
                )
            }
        }
    }
}

fun Context.isNotificationPermissionGranted(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(this, permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
