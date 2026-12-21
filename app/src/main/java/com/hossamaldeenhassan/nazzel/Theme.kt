package com.hossamaldeenhassan.nazzel

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * One identity across phone and desktop (Desktop 0.1.3/0.1.4): warm cream
 * paper, deep petrol panels, copper actions. The accent picker only swaps
 * the action colour inside that identity; old stored keys fall back to
 * copper instead of resurrecting the old dark blue theme.
 */
object NazzelColors {
    val Paper = Color(0xFFF6F1E7)
    val Card = Color(0xFFFFFDF8)
    val CardEdge = Color(0xFFE7DCC8)
    val Petrol = Color(0xFF0D2F33)
    val Petrol2 = Color(0xFF144047)
    val Ink = Color(0xFF17333A)
    val Muted = Color(0xFF6D7A74)
    val Copper = Color(0xFFC96F2E)
    val CopperSoft = Color(0xFFF7E3CF)
    val Teal = Color(0xFF17705F)
    val TealSoft = Color(0xFFDCEFE6)
    val Danger = Color(0xFFB3382C)
    val Field = Color(0xFFFBF7EE)
    val OnPetrol = Color(0xFFD7E6E0)
    val OnPetrolMuted = Color(0xFF8FB3AA)
}

data class AccentOption(val key: String, val color: Color)

val accentOptions = listOf(
    AccentOption("copper", NazzelColors.Copper),
    AccentOption("teal", NazzelColors.Teal),
    AccentOption("petrol", NazzelColors.Petrol2)
)

fun accentColor(key: String): Color =
    accentOptions.firstOrNull { it.key == key }?.color ?: NazzelColors.Copper

@Composable
fun NazzelTheme(accentKey: String, content: @Composable () -> Unit) {
    val accent = accentColor(accentKey)
    val scheme = lightColorScheme(
        primary = accent,
        onPrimary = Color.White,
        primaryContainer = NazzelColors.CopperSoft,
        onPrimaryContainer = NazzelColors.Ink,
        secondary = NazzelColors.Petrol,
        onSecondary = Color.White,
        secondaryContainer = NazzelColors.TealSoft,
        onSecondaryContainer = NazzelColors.Ink,
        tertiary = NazzelColors.Teal,
        onTertiary = Color.White,
        background = NazzelColors.Paper,
        onBackground = NazzelColors.Ink,
        surface = NazzelColors.Card,
        onSurface = NazzelColors.Ink,
        surfaceVariant = NazzelColors.Field,
        onSurfaceVariant = NazzelColors.Muted,
        outline = NazzelColors.CardEdge,
        outlineVariant = NazzelColors.CardEdge,
        error = NazzelColors.Danger,
        onError = Color.White,
        errorContainer = Color(0xFFF9E2DE),
        onErrorContainer = NazzelColors.Danger
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

/** Layout direction only. Locale is applied in MainActivity.attachBaseContext
 * so Compose keeps the real Activity as LocalContext. */
@Composable
fun ProvideLocale(language: String, content: @Composable () -> Unit) {
    val direction = if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(LocalLayoutDirection provides direction, content = content)
}

@Composable
fun AccentSwatch(option: AccentOption, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(option.color)
            .border(
                width = if (selected) 3.dp else 1.dp,
                color = if (selected) NazzelColors.Ink else NazzelColors.CardEdge,
                shape = CircleShape
            )
            .clickable { onClick() }
    )
}

/** Numbered step badge, matching the desktop cards. */
@Composable
fun StepBadge(step: String) {
    Box(
        Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(NazzelColors.Copper),
        contentAlignment = Alignment.Center
    ) {
        Text(
            step,
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
    }
}

/** The one card shape used everywhere: cream card, soft edge, step + title. */
@Composable
fun NazzelCard(
    step: String? = null,
    title: String? = null,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Card(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = NazzelColors.Card),
        border = BorderStroke(1.dp, NazzelColors.CardEdge)
    ) {
        Column(Modifier.padding(16.dp)) {
            if (title != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (step != null) {
                        StepBadge(step)
                        Spacer(Modifier.width(10.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = NazzelColors.Ink
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = NazzelColors.Muted
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
            content()
        }
    }
}

/** Small status pill: done = teal, failed = danger, running = copper. */
@Composable
fun StatusPill(text: String, kind: String) {
    val (bg, fg) = when (kind) {
        "done" -> NazzelColors.TealSoft to NazzelColors.Teal
        "failed" -> Color(0xFFF9E2DE) to NazzelColors.Danger
        "running" -> NazzelColors.CopperSoft to NazzelColors.Copper
        else -> NazzelColors.Field to NazzelColors.Muted
    }
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 3.dp)
    ) {
        Text(
            text, color = fg, style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold
        )
    }
}
