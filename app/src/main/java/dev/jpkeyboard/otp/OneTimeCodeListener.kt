package dev.jpkeyboard.otp

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.jpkeyboard.settings.Prefs

/**
 * 通知（SMS アプリ・Gmail など）から認証コードを拾う。中身は記録せず、見つけたコードだけを
 * OneTimeCodeStore に渡す。利用者が「通知へのアクセス」を許可したときだけ動く。
 */
class OneTimeCodeListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName || sbn.isOngoing) return
        if (!Prefs(this).oneTimeCode) return
        OneTimeCodeStore.report(textOf(sbn.notification), sbn.packageName, "n:${sbn.key}:${sbn.postTime}")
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
