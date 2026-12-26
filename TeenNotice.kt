package app.family.igguard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

internal object TeenNotice {
    const val CHANNEL = "teen_told"
    val CHANNEL_NAME get() = both("Convoy 正通知家長 · Convoy is telling your parent", "Convoy is telling your parent")
    const val OPEN_HELP_ACTION = "app.family.igguard.OPEN_HELP"
    val TITLE get() = both("Convoy 正通知家長 · Convoy is telling your parent", "Convoy is telling your parent")
    val BODY get() = both("有一個對話看來有風險。這個判斷可能出錯。需要時，協助只需一按。\nA chat looked risky. This can be wrong. Help is one tap away.", "A chat looked risky. This can be wrong. Help is one tap away.")
    val CARD_HELP get() = both("需要協助 · Get help", "Get help")
    val CARD_OK get() = both("知道了 · OK", "OK")
    const val CARD_TAG = "teen_told_card"
    private const val CARD_PENDING = "teen_told_card_pending"

    enum class Kind(val id: Int) { ALERT(7004), SCORES(7005) }

    private fun canPost(ctx: Context, manager: NotificationManager): Boolean =
        !(Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) &&
            manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    fun tell(ctx: Context, kind: Kind) {
        try {
            val manager = ctx.getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(NotificationChannel(CHANNEL, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT))
            if (manager == null || !canPost(ctx, manager)) { LocalVault.preferences(ctx).edit().putBoolean(CARD_PENDING, true).commit(); return }
            val open = PendingIntent.getActivity(ctx, kind.id, Intent(ctx, MainActivity::class.java).setAction(OPEN_HELP_ACTION), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            manager.notify(kind.id, Notification.Builder(ctx, CHANNEL).setSmallIcon(GuardEngine.notificationIcon(ctx)).setColor(GuardEngine.NOTIFICATION_COLOR)
                .setContentTitle(TITLE).setContentText(BODY.replace("\n", " ")).setStyle(Notification.BigTextStyle().bigText(BODY))
                .setContentIntent(open).setAutoCancel(true).build())
        } catch (_: RuntimeException) { LocalVault.preferences(ctx).edit().putBoolean(CARD_PENDING, true).commit() }
    }

    fun cardPending(ctx: Context): Boolean = LocalVault.preferences(ctx).getBoolean(CARD_PENDING, false)
    fun clearCard(ctx: Context) { LocalVault.preferences(ctx).edit().remove(CARD_PENDING).commit() }
}
