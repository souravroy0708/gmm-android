package com.gmmdistributors.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * GMM is a small company: Director Chikur Kumar Ray checks every order himself. After ordering, the customer
 * sends the order to him on WhatsApp (he gets the WhatsApp notification) so he can approve it and give the delivery
 * date, and the customer knows WhatsApp is THE place for anything about the order.
 */
object Director {
    fun name(lang: String) = if (lang == "bn") "চিকুর কুমার রায়" else "Chikur Kumar Ray"
    /** Short, respectful form used on buttons. */
    fun short(lang: String) = if (lang == "bn") "ডিরেক্টর চিকুর বাবু" else "Director Chikur Ji"
}

/**
 * "Next step: talk to the Director" card.
 *
 * @param sent      this order was already sent on WhatsApp from this phone (button turns into "send again")
 * @param onWhatsApp null hides the WhatsApp button (no number set in the admin)
 * @param onCall     null hides the call button
 * @param onDark     for the green full-screen "order placed" page
 */
@Composable
fun DirectorStepCard(
    lang: String,
    sent: Boolean,
    onWhatsApp: (() -> Unit)?,
    onCall: (() -> Unit)?,
    onDark: Boolean = false,
    step: String? = null,
) {
    val bn = lang == "bn"
    val ink = if (onDark) Color.White else TextMain
    val sub = if (onDark) MutedOnDark else Muted
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
            .background(if (onDark) Color.White.copy(alpha = 0.12f) else WhatsAppGreen.copy(alpha = 0.08f))
            .border(1.5.dp, WhatsAppGreen.copy(alpha = if (onDark) 0.9f else 0.55f), RoundedCornerShape(20.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            (step?.let { "$it " } ?: "") + if (bn) "ডিরেক্টরকে অর্ডারটি জানান" else "Tell the Director about your order",
            style = MaterialTheme.typography.titleLarge, color = ink,
        )
        Text(
            if (bn) "GMM একটি ছোট জৈব সংস্থা। ডিরেক্টর ${Director.name(lang)} নিজে প্রতিটি অর্ডার দেখেন। হোয়াটসঅ্যাপে অর্ডারটি পাঠান: তিনি অর্ডার নিশ্চিত করবেন আর কবে ডেলিভারি হবে জানাবেন। অর্ডার নিয়ে যে কোনো কথা হোয়াটসঅ্যাপেই বলুন।"
            else "GMM is a small organic company. Director ${Director.name(lang)} checks every order himself. Send your order on WhatsApp: he will approve it and tell you the delivery date. For anything about your order, talk to him on WhatsApp.",
            style = MaterialTheme.typography.bodyMedium, color = sub,
        )
        if (sent) {
            Text(
                if (bn) "✓ হোয়াটসঅ্যাপে পাঠানো হয়েছে। উত্তর না এলে আবার পাঠান বা ফোন করুন।"
                else "✓ Sent on WhatsApp. No reply yet? Send again or call.",
                style = MaterialTheme.typography.bodyMedium, color = if (onDark) SunGold else AccentGreen,
            )
        }
        if (onWhatsApp != null) {
            BigButton(
                text = when {
                    sent && bn -> "💬 আবার হোয়াটসঅ্যাপে পাঠান"
                    sent -> "💬 Send again on WhatsApp"
                    bn -> "💬 ${Director.short(lang)}-কে হোয়াটসঅ্যাপে পাঠান"
                    else -> "💬 Send to ${Director.short(lang)} on WhatsApp"
                },
                whatsapp = true,
                onClick = onWhatsApp,
            )
        }
        if (onCall != null) {
            GhostButton(text = if (bn) "📞 ডিরেক্টরকে ফোন করুন" else "📞 Call the Director", onDark = onDark, onClick = onCall)
        }
    }
}

/** One-line reminder (Orders list, checkout): WhatsApp is how ordering works at GMM. */
@Composable
fun DirectorReminder(lang: String, onWhatsApp: (() -> Unit)?, modifier: Modifier = Modifier) {
    val bn = lang == "bn"
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(WhatsAppGreen.copy(alpha = 0.09f)).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            if (bn) "অর্ডার করার পর ডিরেক্টর ${Director.name(lang)}-কে হোয়াটসঅ্যাপে জানান। তিনি অর্ডার নিশ্চিত করে ডেলিভারির দিন বলবেন।"
            else "After ordering, message Director ${Director.name(lang)} on WhatsApp. He confirms your order and tells you the delivery date.",
            style = MaterialTheme.typography.bodySmall, color = TextMain, modifier = Modifier.weight(1f),
        )
        if (onWhatsApp != null) SmallPill("💬 WhatsApp", whatsapp = true, onClick = onWhatsApp)
    }
}
