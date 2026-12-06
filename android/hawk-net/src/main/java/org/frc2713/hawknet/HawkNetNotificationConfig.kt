package org.frc2713.hawknet

import android.app.PendingIntent

/**
 * Customizable notification metadata for [HawkNetService].
 *
 * Apps opting in to screen-off relaying can customize the notification channel, title,
 * text, icon, tap target ([contentIntent]), and optional stop action label.
 */
data class HawkNetNotificationConfig(
    val channelId: String = DEFAULT_CHANNEL_ID,
    val channelName: String = DEFAULT_CHANNEL_NAME,
    val channelDescription: String = DEFAULT_CHANNEL_DESCRIPTION,
    val notificationId: Int = DEFAULT_NOTIFICATION_ID,
    val title: String = DEFAULT_TITLE,
    val contentText: String = DEFAULT_CONTENT_TEXT,
    val smallIconResId: Int = android.R.drawable.stat_sys_data_bluetooth,
    val contentIntent: PendingIntent? = null,
    val stopActionLabel: String? = DEFAULT_STOP_ACTION_LABEL,
) {
    init {
        require(channelId.isNotBlank()) { "channelId must not be blank" }
        require(channelName.isNotBlank()) { "channelName must not be blank" }
        require(notificationId > 0) { "notificationId must be positive" }
        require(title.isNotBlank()) { "title must not be blank" }
    }

    companion object {
        const val DEFAULT_CHANNEL_ID = "hawk_net_relay"
        const val DEFAULT_CHANNEL_NAME = "HawkNet Mesh Relay"
        const val DEFAULT_CHANNEL_DESCRIPTION =
            "Keeps the encrypted BLE Mesh syncing while the screen is off"
        const val DEFAULT_NOTIFICATION_ID = 2713
        const val DEFAULT_TITLE = "HawkNet Mesh Active"
        const val DEFAULT_CONTENT_TEXT = "Relaying encrypted scouting Records over BLE"
        const val DEFAULT_STOP_ACTION_LABEL = "Stop"
    }
}
