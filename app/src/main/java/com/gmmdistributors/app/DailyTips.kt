package com.gmmdistributors.app

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.time.Duration
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Daily organic tip, twice a day: ~10:00 and ~19:00 India time (IST, whatever the phone's own time zone).
 *
 * Entirely on the phone: no server, no Firebase, no internet, no background job, no tracking.
 *  - Tips: assets/organic_tips.tsv (301 tips, English + Bengali). Each phone shows every tip once before any repeats
 *    (~5 months), starting at a random place so neighbours do not get the same tip on the same day.
 *  - Timing: one NON-wakeup alarm (AlarmManager.RTC). It never wakes a sleeping phone: Android shows the tip the next
 *    time the phone is awake after 10:00 / 19:00 (screen on, a call, a message). No exact-alarm permission (Play restricts
 *    it), nothing runs in between, so battery use is effectively zero. A tip more than 3 hours late is skipped, and a
 *    missed tip is simply missed. Re-armed when it fires and after reboot, app update or clock / time-zone change.
 *  - Each notification ends with a "try our products" line and a Shop button that opens the matching category or product.
 *  - Customers can switch it off in Profile > Notifications, from the notification itself, or in Android settings
 *    (own channel "Daily organic tip").
 */
object DailyTips {
    const val CHANNEL = "daily_tips"
    private const val NOTIFICATION_ID = 7100
    private const val REQ_ALARM = 7101
    const val ACTION_FIRE = "com.gmmdistributors.app.DAILY_TIP"
    const val ACTION_OFF = "com.gmmdistributors.app.DAILY_TIP_OFF"
    private const val EXTRA_SLOT = "slot"

    val IST: ZoneId = ZoneId.of("Asia/Kolkata")
    /** Morning and evening times (IST). */
    val SLOTS: List<LocalTime> = listOf(LocalTime.of(10, 0), LocalTime.of(19, 0))
    /** A tip that could not be shown within this time of its slot (phone asleep or off) is skipped, never shown at night. */
    private val MAX_LATE: Duration = Duration.ofHours(3)

    data class Tip(val id: Int, val cta: String, val en: String, val bn: String) {
        fun text(lang: String) = if (lang == "bn" && bn.isNotBlank()) bn else en
    }

    @Volatile private var tipsCache: List<Tip>? = null

    fun tips(context: Context): List<Tip> = tipsCache ?: synchronized(this) {
        tipsCache ?: runCatching {
            context.assets.open("organic_tips.tsv").bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.filter { it.isNotBlank() && !it.startsWith("#") }.mapNotNull { line ->
                    val f = line.split('\t')
                    val id = f.getOrNull(0)?.trim()?.toIntOrNull() ?: return@mapNotNull null
                    if (f.size < 4 || f[2].isBlank()) null else Tip(id, f[1].trim(), f[2].trim(), f[3].trim())
                }.toList()
            }
        }.getOrDefault(emptyList()).also { tipsCache = it }
    }

    // ---------- when ----------

    /** Next 10:00 or 19:00 IST strictly after [now]. */
    fun nextSlot(now: ZonedDateTime = ZonedDateTime.now(IST)): Pair<ZonedDateTime, Int> {
        val ist = now.withZoneSameInstant(IST)
        for (day in 0..1) {
            val date = ist.toLocalDate().plusDays(day.toLong())
            SLOTS.forEachIndexed { i, t ->
                val at = ZonedDateTime.of(date, t, IST)
                if (at.isAfter(ist)) return at to i
            }
        }
        return ZonedDateTime.of(ist.toLocalDate().plusDays(1), SLOTS[0], IST) to 0  // not reached
    }

    /** Arms the alarm for the next slot (or cancels it when the customer switched tips off). Safe to call often. */
    fun schedule(context: Context) {
        val ctx = context.applicationContext
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = alarmIntent(ctx, slot = -1)
        if (!Prefs(ctx).dailyTips || tips(ctx).isEmpty()) {
            am.cancel(pi)
            return
        }
        val (at, slot) = nextSlot()
        val fire = alarmIntent(ctx, slot)
        // RTC (not RTC_WAKEUP): never wakes the phone. Delivered the next time the phone is awake anyway.
        am.set(AlarmManager.RTC, at.toInstant().toEpochMilli(), fire)
    }

    private fun alarmIntent(ctx: Context, slot: Int): PendingIntent {
        val i = Intent(ctx, DailyTipReceiver::class.java).setAction(ACTION_FIRE)
        if (slot >= 0) i.putExtra(EXTRA_SLOT, slot)
        // One alarm at a time: same request code + FLAG_UPDATE_CURRENT replaces the previous one.
        return PendingIntent.getBroadcast(ctx, REQ_ALARM, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** Most recent slot at or before [now], e.g. today 10:00 at 11:30. */
    private fun currentSlot(now: ZonedDateTime): Pair<ZonedDateTime, Int> {
        val ist = now.withZoneSameInstant(IST)
        for (day in 0 downTo -1) {
            val date = ist.toLocalDate().plusDays(day.toLong())
            for (i in SLOTS.indices.reversed()) {
                val at = ZonedDateTime.of(date, SLOTS[i], IST)
                if (!at.isAfter(ist)) return at to i
            }
        }
        return ZonedDateTime.of(ist.toLocalDate().minusDays(1), SLOTS.last(), IST) to SLOTS.lastIndex
    }

    /** Shows the tip for the slot that just started, at most once per slot, and only within [MAX_LATE] of it. */
    fun deliverDue(context: Context, now: ZonedDateTime = ZonedDateTime.now(IST)) {
        val ctx = context.applicationContext
        val prefs = Prefs(ctx)
        if (!prefs.dailyTips) return
        val (slotAt, slot) = currentSlot(now)
        val key = "${slotAt.toLocalDate()}#$slot"
        if (prefs.tipLastSlot == key) return
        if (Duration.between(slotAt, now).compareTo(MAX_LATE) > 0) return  // too late: wait for the next slot
        val tip = nextTip(ctx) ?: return
        if (show(ctx, tip, slot, prefs.language)) {
            prefs.tipLastSlot = key
            markShown(prefs, tip.id)
        }
    }

    // ---------- which tip (never the same twice until all are shown) ----------

    private fun shownIds(prefs: Prefs): MutableSet<Int> =
        prefs.tipsShown.split(',').mapNotNull { it.trim().toIntOrNull() }.toMutableSet()

    fun nextTip(context: Context): Tip? {
        val all = tips(context)
        if (all.isEmpty()) return null
        val prefs = Prefs(context)
        var shown = shownIds(prefs)
        if (all.all { it.id in shown }) { shown = mutableSetOf(); prefs.tipsShown = "" }  // full cycle done: start again
        if (prefs.tipsOffset < 0) prefs.tipsOffset = (all.indices).random()          // random start per phone
        val start = prefs.tipsOffset % all.size
        return (all.indices).asSequence().map { all[(start + it) % all.size] }.first { it.id !in shown }
    }

    private fun markShown(prefs: Prefs, id: Int) {
        val s = shownIds(prefs)
        s.add(id)
        prefs.tipsShown = s.sorted().joinToString(",")
    }

    // ---------- what it looks like ----------

    private data class Cta(val link: String, val en: String, val bn: String)

    private val CTAS = mapOf(
        "A" to Cta("kind:all", "Try GMM's 100% organic products today.", "আজই GMM-এর ১০০% জৈব পণ্য ব্যবহার করে দেখুন।"),
        "S" to Cta("kind:soil-boosters", "Give your soil GMM organic soil boosters.", "মাটির যত্নে GMM জৈব মাটি বুস্টার ব্যবহার করে দেখুন।"),
        "H" to Cta("kind:humic-granules", "Try GMM humic & seaweed granules.", "GMM হিউমিক ও শৈবাল দানা ব্যবহার করে দেখুন।"),
        "F" to Cta("kind:organic-manure", "Try GMM organic & vermicompost manure.", "GMM জৈব ও কেঁচো সার ব্যবহার করে দেখুন।"),
        "P" to Cta("kind:organic-pesticides", "Protect your crop with GMM bio-pesticides.", "GMM জৈব কীটনাশক দিয়ে ফসল বাঁচান।"),
        "O" to Cta("kind:organic-food", "Taste GMM organic food at home.", "বাড়িতে GMM-এর জৈব খাদ্যের স্বাদ নিন।"),
        "NEEM" to Cta("product:gmm-neem-shakti-1500ppm", "Try GMM Neem Shakti.", "GMM নিম শক্তি ব্যবহার করে দেখুন।"),
        "TRICHO" to Cta("product:gmm-tricho-guard-bio-fungicide", "Try GMM Tricho Guard.", "GMM ট্রাইকো গার্ড ব্যবহার করে দেখুন।"),
        "BEAU" to Cta("product:gmm-beauveria-bio-pest-shield", "Try GMM Beauveria Bio Pest Shield.", "GMM বিউভেরিয়া বায়ো পেস্ট শিল্ড ব্যবহার করে দেখুন।"),
        "VERMI" to Cta("product:gmm-pure-vermicompost-gold", "Try GMM Pure Vermicompost Gold.", "GMM খাঁটি ভার্মিকম্পোস্ট গোল্ড ব্যবহার করে দেখুন।"),
        "RICE" to Cta("product:gmm-organic-gobindobhog-rice", "Taste GMM organic Gobindobhog rice.", "GMM-এর জৈব গোবিন্দভোগ চালের স্বাদ নিন।"),
        "OIL" to Cta("product:gmm-cold-pressed-mustard-oil", "Cook with GMM cold-pressed mustard oil.", "GMM ঘানির সরষের তেলে রান্না করে দেখুন।"),
        "HONEY" to Cta("product:gmm-raw-forest-honey", "Taste GMM raw forest honey.", "GMM-এর কাঁচা বনের মধুর স্বাদ নিন।"),
        "GUR" to Cta("product:gmm-nolen-gur", "Taste GMM nolen gur this season.", "এই মরসুমে GMM-এর নলেন গুড়ের স্বাদ নিন।"),
    )

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Daily organic tip · প্রতিদিনের জৈব কথা",
                NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "One organic farming or food tip at about 10 AM and 7 PM"
            })
        }
    }

    /** Builds and posts the notification. Returns false when Android does not allow notifications for the app. */
    fun show(context: Context, tip: Tip, slot: Int, lang: String): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        ensureChannel(context)
        val bn = lang == "bn"
        val cta = CTAS[tip.cta] ?: CTAS.getValue("A")
        val title = when {
            slot == 0 && bn -> "🌱 আজ সকালের জৈব কথা"
            slot == 0 -> "🌱 Organic tip of the morning"
            bn -> "🌙 আজ সন্ধ্যার জৈব কথা"
            else -> "🌙 Organic tip of the evening"
        }
        val body = tip.text(lang)
        val ctaLine = "👉 " + if (bn) cta.bn else cta.en
        val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(Push.EXTRA_LINK, cta.link)
        val openPi = PendingIntent.getActivity(context, NOTIFICATION_ID, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val offPi = PendingIntent.getBroadcast(context, NOTIFICATION_ID + 1,
            Intent(context, DailyTipReceiver::class.java).setAction(ACTION_OFF),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_gmm)
            .setColor(0xFF1F6B3A.toInt())
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$body\n\n$ctaLine"))
            .setContentIntent(openPi)
            .addAction(0, if (bn) "🛒 এখনই দেখুন" else "🛒 Shop now", openPi)
            .addAction(0, if (bn) "বন্ধ করুন" else "Turn off", offPi)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .build()
        return runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, n) }.isSuccess
    }

    /** "Turn off" from the notification or the switch in Profile. */
    fun setEnabled(context: Context, on: Boolean) {
        Prefs(context).dailyTips = on
        if (!on) NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        schedule(context)
    }
}

/** The alarm and the "Turn off" button (private to the app). */
class DailyTipReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()  // reading the small tips file takes milliseconds; kept off the main thread anyway
        Thread {
            try {
                when (intent.action) {
                    DailyTips.ACTION_FIRE -> {
                        DailyTips.deliverDue(context)
                        DailyTips.schedule(context)  // arm the next slot
                    }
                    DailyTips.ACTION_OFF -> DailyTips.setEnabled(context, false)
                }
            } finally {
                pending.finish()
            }
        }.start()
    }
}

/**
 * Alarms are wiped on reboot and can drift on clock / time-zone changes or an app update: re-arm.
 * Exported only because Android delivers these system broadcasts that way; it can do nothing but re-arm.
 */
class DailyTipRescheduler : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> DailyTips.schedule(context)
        }
    }
}
