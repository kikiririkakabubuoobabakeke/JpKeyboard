package dev.jpkeyboard.context

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/** 端末に入っているブラウザ。初期状態で文脈の対象外にする。 */
object BrowserPackages {

    fun query(context: Context): Set<String> {
        // ホストなしの URL にする。特定ドメインだけを開くアプリ（YouTube など）は拾わず、汎用ブラウザだけが一致する
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("http://"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        return context.packageManager
            .queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
            .mapTo(HashSet()) { it.activityInfo.packageName }
    }
}
