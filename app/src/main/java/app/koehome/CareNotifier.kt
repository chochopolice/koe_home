package app.koehome

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 家族への通知 (SMS)。
 *
 * こえホームが最後に開かれてから 24・48・72 時間たつごとに、登録した番号へ SMS を送る。
 * - こえホームを開く (= スマホを使う) と数え直す。端末の再起動も「使っている」とみなして数え直す。
 * - 72 時間で打ち止め。送る時刻は問わない (深夜でも送る)。本人への事前予告は出さない。
 * - サーバーは使わず、この端末から直接送る。したがって電源が切れているとき・圏外のときは送れない。
 */
object CareNotifier {
    private const val PREFS = "koehome"
    private const val KEY_ENABLED = "careEnabled"
    private const val KEY_NAME = "careName"
    private const val KEY_NUMBERS = "careNumbers"
    private const val KEY_TEST_MODE = "careTestMode"
    private const val KEY_LAST_SEEN = "careLastSeen"
    private const val KEY_SENT_STAGE = "careSentStage"
    private const val KEY_LAST_RESULT = "careLastResult"
    private const val KEY_LAST_RESULT_AT = "careLastResultAt"
    const val ACTION_SMS_SENT = "app.koehome.CARE_SMS_SENT"

    private const val DAY_MS = 24 * 60 * 60 * 1000L
    private const val TEST_UNIT_MS = 2 * 60 * 1000L     // 動作確認モード: 24時間を2分に縮める
    private const val RETRY_MS = 30 * 60 * 1000L        // 送れなかったときに、もう一度試すまでの時間

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_ENABLED, false)
    fun name(c: Context): String = prefs(c).getString(KEY_NAME, "").orEmpty()
    fun numbers(c: Context): List<String> = CareLogic.parseNumbers(prefs(c).getString(KEY_NUMBERS, "").orEmpty())

    /** 動作確認モードは、開発用 (デバッグ版) のアプリでだけ効く。 */
    fun isDebuggable(c: Context): Boolean = (c.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    fun isTestMode(c: Context): Boolean = isDebuggable(c) && prefs(c).getBoolean(KEY_TEST_MODE, false)

    fun hasPermission(c: Context): Boolean =
        c.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    private fun unitMs(c: Context): Long = if (isTestMode(c)) TEST_UNIT_MS else DAY_MS

    fun save(c: Context, enabled: Boolean, name: String, numbers: List<String>, testMode: Boolean) {
        prefs(c).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putString(KEY_NAME, name.trim())
            .putString(KEY_NUMBERS, numbers.joinToString(","))
            .putBoolean(KEY_TEST_MODE, testMode)
            .apply()
        touch(c)
    }

    /** こえホームが開かれた・端末が再起動した → いまを起点に数え直す。 */
    fun touch(c: Context) {
        if (isEnabled(c)) {
            prefs(c).edit().putLong(KEY_LAST_SEEN, System.currentTimeMillis()).putInt(KEY_SENT_STAGE, 0).apply()
        }
        schedule(c)
    }

    private fun pending(c: Context): PendingIntent = PendingIntent.getBroadcast(
        c, 0, Intent(c, CareReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** 次の段階の時刻に目覚ましをかける。無効・番号なし・打ち止め後は目覚ましを外す。 */
    fun schedule(c: Context) {
        val alarms = c.getSystemService(AlarmManager::class.java) ?: return
        val p = prefs(c)
        val sent = p.getInt(KEY_SENT_STAGE, 0)
        if (!isEnabled(c) || numbers(c).isEmpty() || sent >= CareLogic.MAX_STAGE) {
            alarms.cancel(pending(c))
            return
        }
        val now = System.currentTimeMillis()
        val at = maxOf(p.getLong(KEY_LAST_SEEN, now) + (sent + 1) * unitMs(c), now + 5_000)
        // 省電力中でも鳴る目覚まし。分単位の正確さは要らないので「正確な目覚まし」の許可は使わない。
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(c))
    }

    /** 目覚ましが鳴ったとき: 届いている段階のうち未送信のいちばん新しいものを送る。 */
    fun check(c: Context) {
        if (!isEnabled(c)) return
        val p = prefs(c)
        val now = System.currentTimeMillis()
        val lastSeen = p.getLong(KEY_LAST_SEEN, 0L)
        if (lastSeen == 0L) {
            touch(c)
            return
        }
        val due = CareLogic.stageDue(now - lastSeen, unitMs(c))
        if (due > p.getInt(KEY_SENT_STAGE, 0)) {
            if (send(c, CareLogic.message(due, name(c)))) {
                p.edit().putInt(KEY_SENT_STAGE, due).apply()
            } else {
                // 許可がない・圏外など。少し待ってもう一度試す。
                c.getSystemService(AlarmManager::class.java)
                    ?.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + RETRY_MS, pending(c))
                return
            }
        }
        schedule(c)
    }

    /** 送信の結果を控えておく (設定画面の「状態」に出す。原因の切り分け用)。 */
    fun recordResult(c: Context, text: String) {
        prefs(c).edit().putString(KEY_LAST_RESULT, text).putLong(KEY_LAST_RESULT_AT, System.currentTimeMillis()).apply()
    }

    /** 端末から返ってきた送信結果の番号を、読める言葉にする。 */
    fun describeResult(resultCode: Int): String = when (resultCode) {
        android.app.Activity.RESULT_OK -> "送信できました"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "送れませんでした（機内モード、または電波がオフ）"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "送れませんでした（圏外）"
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "送れませんでした（回線側のエラー。SMSが使えない契約の可能性）"
        else -> "送れませんでした（エラー番号 $resultCode）"
    }

    /** 設定画面に出す、いまの状態。 */
    fun status(c: Context): String {
        val p = prefs(c)
        val fmt = SimpleDateFormat("M/d H:mm", Locale.JAPAN)
        val lines = ArrayList<String>()
        lines.add("SMSの許可：" + if (hasPermission(c)) "あり" else "なし（このままでは送れません）")
        if (isEnabled(c)) {
            val lastSeen = p.getLong(KEY_LAST_SEEN, 0L)
            val sent = p.getInt(KEY_SENT_STAGE, 0)
            if (lastSeen > 0) lines.add("最後に開いた時刻：" + fmt.format(Date(lastSeen)))
            lines.add("送信ずみの段階：$sent / ${CareLogic.MAX_STAGE}")
            if (lastSeen > 0 && sent < CareLogic.MAX_STAGE) {
                lines.add("次の通知の目安：" + fmt.format(Date(lastSeen + (sent + 1) * unitMs(c))) + " ごろ")
            }
        } else {
            lines.add("通知：オフ")
        }
        val at = p.getLong(KEY_LAST_RESULT_AT, 0L)
        lines.add("前回の送信：" + if (at > 0) fmt.format(Date(at)) + " " + p.getString(KEY_LAST_RESULT, "") else "まだありません")
        return lines.joinToString("\n")
    }

    private fun sentIntent(c: Context): PendingIntent = PendingIntent.getBroadcast(
        c, 1, Intent(c, CareReceiver::class.java).setAction(ACTION_SMS_SENT),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** 登録した全員に SMS を送る。1件でも送信を受け付けられたら true。 */
    fun send(c: Context, text: String): Boolean {
        if (!hasPermission(c)) {
            recordResult(c, "送れませんでした（SMSの許可がありません）")
            return false
        }
        val to = numbers(c)
        if (to.isEmpty()) {
            recordResult(c, "送れませんでした（通知先の番号がありません）")
            return false
        }
        var accepted = false
        for (number in to) {
            try {
                val sms = if (Build.VERSION.SDK_INT >= 31) {
                    c.getSystemService(SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    SmsManager.getDefault()
                } ?: continue
                val parts = sms.divideMessage(text)
                // 端末が「送れた / 送れなかった」を知らせてくれるよう、結果の受け口を付ける
                val results = ArrayList<PendingIntent>()
                for (i in 0 until parts.size) results.add(sentIntent(c))
                sms.sendMultipartTextMessage(number, null, parts, results, null)
                accepted = true
            } catch (e: Exception) {
                // この番号には送れなかった。ほかの番号は続ける。
                recordResult(c, "送れませんでした（${e.javaClass.simpleName}）")
            }
        }
        if (accepted) recordResult(c, "送信を依頼しました（結果待ち）")
        return accepted
    }
}

/** 目覚まし (AlarmManager) と、SMS の送信結果を受け取る窓口。 */
class CareReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == CareNotifier.ACTION_SMS_SENT) {
            CareNotifier.recordResult(context, CareNotifier.describeResult(resultCode))
        } else {
            CareNotifier.check(context)
        }
    }
}
