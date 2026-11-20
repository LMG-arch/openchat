package openchat.client.android.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape

/**
 * Design-token bridge (T-P5-07 / spec 10.8). Business pages read MaterialTheme
 * and [LocalOpenchatSpacing] only; adding a theme never requires touching them.
 */
@Immutable
data class OpenchatSpacing(
    val base: Dp,
    val section: Dp,
)

val LocalOpenchatSpacing = staticCompositionLocalOf { OpenchatSpacing(base = 4.dp, section = 12.dp) }

/** The resolved theme definition, for display-only settings pages. */
val LocalThemeDefinition = staticCompositionLocalOf<ThemeDefinition> {
    error("LocalThemeDefinition read outside OpenchatTheme")
}

@Composable
fun OpenchatTheme(
    selection: ThemeSelection = ThemeSelection(),
    systemDark: Boolean = isSystemInDarkTheme(),
    catalog: ThemeCatalog = ThemeCatalog.BuiltIn,
    content: @Composable () -> Unit,
) {
    OpenchatTheme(
        definition = catalog.resolve(selection, systemDark),
        content = content,
    )
}

@Composable
fun OpenchatTheme(
    definition: ThemeDefinition,
    content: @Composable () -> Unit,
) {
    val tokens = definition.tokens
    val colors = tokens.colors
    val scheme = if (definition.appearance == ThemeAppearance.DARK) {
        darkColorScheme(
            primary = Color(colors.primary),
            onPrimary = Color(colors.onPrimary),
            secondary = Color(colors.secondary),
            background = Color(colors.background),
            surface = Color(colors.surface),
            onBackground = Color(colors.onBackground),
            onSurface = Color(colors.onBackground),
        )
    } else {
        lightColorScheme(
            primary = Color(colors.primary),
            onPrimary = Color(colors.onPrimary),
            secondary = Color(colors.secondary),
            background = Color(colors.background),
            surface = Color(colors.surface),
            onBackground = Color(colors.onBackground),
            onSurface = Color(colors.onBackground),
        )
    }
    val radius = tokens.shape.cornerRadiusDp.dp
    val shapes = Shapes(
        extraSmall = RoundedCornerShape(radius / 2),
        small = RoundedCornerShape(radius),
        medium = RoundedCornerShape(radius),
        large = RoundedCornerShape(radius * 2),
        extraLarge = RoundedCornerShape(radius * 3),
    )
    val spacing = OpenchatSpacing(
        base = tokens.spacing.baseDp.dp,
        section = tokens.spacing.sectionDp.dp,
    )
    val density = LocalDensity.current
    val scaled = Density(
        density = density.density,
        fontScale = density.fontScale * tokens.typography.fontScale,
    )
    CompositionLocalProvider(
        LocalOpenchatSpacing provides spacing,
        LocalThemeDefinition provides definition,
        LocalDensity provides scaled,
    ) {
        MaterialTheme(
            colorScheme = scheme,
            shapes = shapes,
            content = content,
        )
    }
}
