package com.example.qwenaudiolive.ui.theme

import android.graphics.Color as AColor
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import com.example.qwenaudiolive.design.Inter
import com.example.qwenaudiolive.design.LocalDark
import com.example.qwenaudiolive.design.Theme

@Composable
fun QwenTheme(dark: Boolean, content: @Composable () -> Unit) {
    val scheme = remember(dark) {
        val base = if (dark) darkColorScheme() else lightColorScheme()
        val pop = Theme.P.popover.resolve(dark)
        val pill = Theme.P.muted.resolve(dark)
        base.copy(
            primary = Theme.P.primary.resolve(dark),
            onPrimary = Theme.P.primaryForeground.resolve(dark),
            primaryContainer = pill,
            onPrimaryContainer = Theme.P.foreground.resolve(dark),
            secondary = Theme.P.primary.resolve(dark),
            onSecondary = Theme.P.primaryForeground.resolve(dark),
            secondaryContainer = pill,
            onSecondaryContainer = Theme.P.foreground.resolve(dark),
            tertiary = Theme.P.primary.resolve(dark),
            background = Theme.P.background.resolve(dark),
            surface = Theme.P.background.resolve(dark),
            onBackground = Theme.P.foreground.resolve(dark),
            onSurface = Theme.P.foreground.resolve(dark),
            surfaceVariant = pill,
            onSurfaceVariant = Theme.P.mutedForeground.resolve(dark),
            surfaceTint = Theme.P.background.resolve(dark),
            surfaceBright = pop,
            surfaceDim = Theme.P.grouped.resolve(dark),
            surfaceContainerLowest = pop,
            surfaceContainerLow = pop,
            surfaceContainer = pop,
            surfaceContainerHigh = pop,
            surfaceContainerHighest = pill,
            inverseSurface = Theme.P.foreground.resolve(dark),
            inverseOnSurface = Theme.P.background.resolve(dark),
            outline = Theme.P.border.resolve(dark),
            outlineVariant = Theme.P.line2.resolve(dark),
            error = Theme.P.destructive.resolve(dark),
            scrim = androidx.compose.ui.graphics.Color.Black,
        )
    }
    val typography = remember {
        Typography().let { t ->
            t.copy(
                bodyLarge = t.bodyLarge.copy(fontFamily = Inter),
                bodyMedium = t.bodyMedium.copy(fontFamily = Inter),
                labelLarge = t.labelLarge.copy(fontFamily = Inter),
            )
        }
    }
    CompositionLocalProvider(LocalDark provides dark) {
        MaterialTheme(colorScheme = scheme, typography = typography, content = content)
    }
}

fun edgeToEdgeFor(dark: Boolean): SystemBarStyle =
    if (dark) SystemBarStyle.dark(AColor.TRANSPARENT) else SystemBarStyle.light(AColor.TRANSPARENT, AColor.TRANSPARENT)
