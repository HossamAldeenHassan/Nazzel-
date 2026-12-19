package com.hossamaldeenhassan.nazzel

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.Locale

data class AccentOption(val key: String, val color: Color)

val accentOptions = listOf(
    AccentOption("blue", Color(0xFF7C9CFF)),
    AccentOption("violet", Color(0xFFB388FF)),
    AccentOption("green", Color(0xFF6FD08C)),
    AccentOption("amber", Color(0xFFFFB74D)),
    AccentOption("rose", Color(0xFFFF7B8A))
)

fun accentColor(key: String): Color = accentOptions.firstOrNull { it.key == key }?.color ?: accentOptions[0].color

private val bg = Color(0xFF0F1014)

@Composable
fun NazzelTheme(accentKey: String, content: @Composable () -> Unit) {
    val accent = accentColor(accentKey)
    val scheme = darkColorScheme(
        primary = accent,
        onPrimary = Color(0xFF0A0B0F),
        primaryContainer = accent.copy(alpha = 0.22f),
        onPrimaryContainer = Color(0xFFEDEFF6),
        secondary = accent.copy(alpha = 0.85f),
        onSecondary = Color(0xFF0A0B0F),
        background = bg,
        onBackground = Color(0xFFECEEF3),
        surface = Color(0xFF16181F),
        onSurface = Color(0xFFECEEF3),
        surfaceVariant = Color(0xFF20232C),
        onSurfaceVariant = Color(0xFFB9BECB),
        outline = Color(0xFF3A3F4B),
        error = Color(0xFFFF8A80)
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

/** Applies the in-app language to every composable below it, RTL for Arabic. */
@Composable
fun ProvideLocale(language: String, content: @Composable () -> Unit) {
    val base = LocalContext.current
    val localized = remember(language) {
        val loc = Locale(language)
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(loc)
        cfg.setLayoutDirection(loc)
        base.createConfigurationContext(cfg)
    }
    val direction = if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(
        LocalContext provides localized,
        LocalLayoutDirection provides direction,
        content = content
    )
}

@Composable
fun AccentSwatch(option: AccentOption, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(option.color)
            .border(
                width = if (selected) 3.dp else 0.dp,
                color = if (selected) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                shape = CircleShape
            )
            .clickable { onClick() }
    )
}

@Composable
fun placeholderHint(): String = stringResource(R.string.tools_soon)
