package app.lanterna.meter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.TileService

/**
 * Remote controls outside the app: a notification (also on the lock screen) with rewind, play/pause, fast-forward
 * and Back while the app is in the background, and a Quick Settings tile for play/pause.
 */
object Controls {
    private const val CHANNEL = "remote"
    private const val ID = 1

    fun show(c: Context, title: String?) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Remote controls", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Play, pause and skip on the projector from the notification shade and lock screen"
            setShowBadge(false); lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        })
        fun act(icon: Int, label: String, key: String) = Notification.Action.Builder(Icon.createWithResource(c, icon), label,
            PendingIntent.getBroadcast(c, key.hashCode(), Intent(c, KeyReceiver::class.java).putExtra("k", key),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
        val open = PendingIntent.getActivity(c, 0, Intent(c, RemoteActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title?.takeIf { it.isNotBlank() } ?: "Lanterna remote")
            .setContentText("Tap to open the remote")
            .setContentIntent(open).setVisibility(Notification.VISIBILITY_PUBLIC).setOnlyAlertOnce(true)
            .addAction(act(android.R.drawable.ic_media_rew, "Back 10 s", "rew"))
            .addAction(act(android.R.drawable.ic_media_play, "Play / pause", "playpause"))
            .addAction(act(android.R.drawable.ic_media_ff, "Forward", "ff"))
            .addAction(act(android.R.drawable.ic_menu_revert, "Back", "back"))
            .setStyle(Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2))
            .build()
        runCatching { nm.notify(ID, n) }
    }

    fun hide(c: Context) = c.getSystemService(NotificationManager::class.java).cancel(ID)
}

/** Sends one key from the notification, off the main thread. */
class KeyReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val k = i.getStringExtra("k") ?: return
        val done = goAsync()
        Thread { runCatching { Link(c).key(k) }; done.finish() }.start()
    }
}

/** Quick Settings tile: play / pause on the projector without opening anything. */
class PlayTile : TileService() {
    override fun onClick() {
        val c = applicationContext
        Thread { runCatching { Link(c).key("playpause") } }.start()
    }
}
