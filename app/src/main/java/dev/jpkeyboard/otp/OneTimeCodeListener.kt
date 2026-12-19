package dev.jpkeyboard.otp

import android.app.Notification
import android.content.SharedPreferences
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.jpkeyboard.settings.Prefs

/**
 * 通知（SMS アプリ・Gmail など）から認証コードを拾う。中身は記録せず、見つけたコードだけを
 * OneTimeCodeStore に渡す。利用者が「通知へのアクセス」を許可したときだけ動く。
 */
class OneTimeCodeListener : NotificationListenerService() {

    private val sp: SharedPreferences by lazy(LazyThreadSafetyMode.PUBLICATION) {
        getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName || sbn.isOngoing) return
        if (!sp.getBoolean(Prefs.ONE_TIME_CODE, true)) return
        // 通知の時刻（when）か、会話形式なら最後のメッセージの時刻を、届いた時刻にする（残り続けている通知の更新で古いコードを拾わない）
        val n = sbn.notification
        @Suppress("DEPRECATION")
        val lastMessageAt = n.extras.getParcelableArray(Notification.EXTRA_MESSAGES)?.lastOrNull()
            ?.let { (it as? android.os.Bundle)?.getLong("time", 0L) }?.takeIf { it > 0 }
        val sentAt = lastMessageAt ?: n.`when`.takeIf { it > 0 } ?: sbn.postTime
        OneTimeCodeStore.report(textOf(n), sbn.packageName, "n:${sbn.key}:${sbn.postTime}", sentAt)
    }

    private fun textOf(n: Notification): String {
        val e = n.extras
        val parts = ArrayList<CharSequence?>()
        parts += e.getCharSequence(Notification.EXTRA_TITLE)
        parts += e.getCharSequence(Notification.EXTRA_TEXT)
        parts += e.getCharSequence(Notification.EXTRA_BIG_TEXT)
        e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.let { parts += it }
        // メッセージアプリの会話形式の通知は、最後のメッセージだけを見る
        @Suppress("DEPRECATION")
        e.getParcelableArray(Notification.EXTRA_MESSAGES)?.lastOrNull()?.let { m ->
            (m as? android.os.Bundle)?.getCharSequence("text")?.let { parts += it }
        }
        return parts.filterNotNull().joinToString("\n")
    }
}
