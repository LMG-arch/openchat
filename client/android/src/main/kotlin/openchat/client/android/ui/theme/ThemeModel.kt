package openchat.client.android.ui.theme

import kotlinx.serialization.Serializable

/**
 * Versioned theme interface (T-P5-07 / spec 10.8).
 *
 * Theme data is display-only. It never carries business permissions, routing or
 * account data, and the server / Agent never read it. A new legal theme can be
 * added to a [ThemeCatalog] without touching any business page: pages keep
 * reading MaterialTheme / [LocalOpenchatSpacing].
 */
const val THEME_INTERFACE_VERSION: Int = 1

/** Android versionCode this build implements; used for theme compatibility checks. */
const val CLIENT_APP_VERSION_CODE: Int = 1

/** Human-readable application version shown on the theme page. */
const val CLIENT_APP_VERSION_NAME: String = "0.1.0"

enum class ThemeMode {
    /** Default simple light theme. */
    SIMPLE,

    /** Explicit dark theme. */
    DARK,

    /** Follow the operating system light / dark setting. */
    SYSTEM,
}

enum class ThemeAppearance { LIGHT, DARK }

enum class ThemeResourceKind { ICON, IMAGE, FONT }

enum class ThemeStatus { ENABLED, DISABLED }

@Serializable
data class ThemeColors(
    val primary: Long,
    val onPrimary: Long,
    val secondary: Long,
    val background: Long,
    val surface: Long,
    val onBackground: Long,
)

@Serializable
data class ThemeTypography(
    /** Multiplier applied on top of the device font scale; 1.0 keeps the system size. */
    val fontScale: Float = 1.0f,
)

@Serializable
data class ThemeShape(
    val cornerRadiusDp: Int = 12,
)

@Serializable
data class ThemeSpacing(
    val baseDp: Int = 4,
    val sectionDp: Int = 12,
)

@Serializable
data class DesignTokens(
    val colors: ThemeColors,
    val typography: ThemeTypography = ThemeTypography(),
    val shape: ThemeShape = ThemeShape(),
    val spacing: ThemeSpacing = ThemeSpacing(),
)

/** One custom resource declared by a theme. Paths are relative and never executable. */
@Serializable
data class ThemeResourceRef(
    val kind: ThemeResourceKind,
    val name: String,
    val path: String,
    val sizeBytes: Long,
)

/**
 * The versioned theme interface. All fields required by spec 10.8 are present:
 * theme id, name, author, version, interface version, compatible app versions
 * and the resource manifest.
 */
@Serializable
data class ThemeDefinition(
    val apiVersion: Int = THEME_INTERFACE_VERSION,
    val themeId: String,
    val name: String,
    val author: String,
    val version: Int = 1,
    val minAppVersion: Int = 1,
    val maxAppVersion: Int? = null,
    val appearance: ThemeAppearance = ThemeAppearance.LIGHT,
    val status: ThemeStatus = ThemeStatus.ENABLED,
    val tokens: DesignTokens,
    val resources: List<ThemeResourceRef> = emptyList(),
)

/** What the user picked. A null [themeId] means one of the three built-in modes. */
@Serializable
data class ThemeSelection(
    val mode: ThemeMode = ThemeMode.SIMPLE,
    val themeId: String? = null,
)

class ThemeValidationException(val problems: List<String>) : IllegalArgumentException(
    problems.joinToString("; "),
)

/**
 * Fail-closed validation for theme content. Only display data is accepted:
 * no scripts, no absolute or parent-relative paths, bounded resource sizes.
 */
object ThemeValidator {
    const val MAX_RESOURCES: Int = 32
    const val MAX_RESOURCE_BYTES: Long = 2L * 1024 * 1024
    const val MAX_TOTAL_RESOURCE_BYTES: Long = 8L * 1024 * 1024

    private val idPattern = Regex("[a-z0-9][a-z0-9._-]{2,63}")
    // Display names may be Chinese; only control characters are forbidden.
    private val namePattern = Regex("[^\\p{Cntrl}]{1,64}")
    private val pathPattern = Regex("[A-Za-z0-9][A-Za-z0-9/._-]{0,127}")
    private val allowedExtensions = mapOf(
        ThemeResourceKind.ICON to setOf("png", "webp", "xml"),
        ThemeResourceKind.IMAGE to setOf("png", "jpg", "jpeg", "webp"),
        ThemeResourceKind.FONT to setOf("ttf", "otf"),
    )

    fun validate(
        theme: ThemeDefinition,
        appVersionCode: Int = CLIENT_APP_VERSION_CODE,
        existingIds: Set<String> = emptySet(),
    ): List<String> {
        val problems = mutableListOf<String>()
        if (!idPattern.matches(theme.themeId)) {
            problems += "themeId must match ${idPattern.pattern}"
        }
        if (theme.themeId in existingIds) {
            problems += "themeId '${theme.themeId}' already exists"
        }
        if (theme.name.isBlank() || !namePattern.matches(theme.name)) {
            problems += "name is empty or too long"
        }
        if (theme.author.isBlank() || !namePattern.matches(theme.author)) {
            problems += "author is empty or too long"
        }
        if (theme.apiVersion != THEME_INTERFACE_VERSION) {
            problems += "unsupported theme interface version ${theme.apiVersion}"
        }
        if (theme.version < 1) problems += "version must be >= 1"
        if (theme.minAppVersion < 1) problems += "minAppVersion must be >= 1"
        val max = theme.maxAppVersion
        if (max != null && max < theme.minAppVersion) {
            problems += "maxAppVersion must be >= minAppVersion"
        }
        if (appVersionCode < theme.minAppVersion || (max != null && appVersionCode > max)) {
            problems += "theme is not compatible with app version $appVersionCode"
        }

        val tokens = theme.tokens
        val colors = tokens.colors
        val allColors = listOf(
            colors.primary,
            colors.onPrimary,
            colors.secondary,
            colors.background,
            colors.surface,
            colors.onBackground,
        )
        if (allColors.any { it !in 0..0xFFFFFFFFL }) {
            problems += "colors must be 32-bit ARGB values"
        }
        if (listOf(colors.primary, colors.background, colors.surface).any { alphaOf(it) == 0 }) {
            problems += "primary, background and surface must not be fully transparent"
        }
        if (tokens.typography.fontScale !in 0.8f..2.0f) {
            problems += "fontScale must be within 0.8..2.0"
        }
        if (tokens.shape.cornerRadiusDp !in 0..48) {
            problems += "cornerRadiusDp must be within 0..48"
        }
        if (tokens.spacing.baseDp !in 0..48) problems += "baseDp must be within 0..48"
        if (tokens.spacing.sectionDp !in 0..96) problems += "sectionDp must be within 0..96"

        if (theme.resources.size > MAX_RESOURCES) {
            problems += "at most $MAX_RESOURCES resources are allowed"
        }
        val paths = mutableSetOf<String>()
        var total = 0L
        theme.resources.forEach { resource ->
            if (!namePattern.matches(resource.name)) {
                problems += "resource name '${resource.name}' is invalid"
            }
            if (!pathPattern.matches(resource.path) || resource.path.contains("..") ||
                resource.path.startsWith("/") || resource.path.contains('\\')
            ) {
                problems += "resource path '${resource.path}' is not a safe relative path"
            }
            if (!paths.add(resource.path)) {
                problems += "duplicate resource path '${resource.path}'"
            }
            val extension = resource.path.substringAfterLast('.', "").lowercase()
            val allowed = allowedExtensions[resource.kind].orEmpty()
            if (extension !in allowed) {
                problems += "resource '${resource.path}' must use one of ${allowed.joinToString()}"
            }
            if (resource.sizeBytes !in 1..MAX_RESOURCE_BYTES) {
                problems += "resource '${resource.path}' exceeds the per-file size limit"
            }
            total += resource.sizeBytes.coerceAtLeast(0)
        }
        if (total > MAX_TOTAL_RESOURCE_BYTES) {
            problems += "resources exceed the total size limit"
        }
        return problems
    }

    fun requireValid(
        theme: ThemeDefinition,
        appVersionCode: Int = CLIENT_APP_VERSION_CODE,
        existingIds: Set<String> = emptySet(),
    ): ThemeDefinition {
        val problems = validate(theme, appVersionCode, existingIds)
        if (problems.isNotEmpty()) throw ThemeValidationException(problems)
        return theme
    }

    private fun alphaOf(color: Long): Int = ((color ushr 24) and 0xFF).toInt()
}

/**
 * Immutable catalog of selectable themes. Business pages never reference theme
 * ids; they only consume the resolved [ThemeDefinition] through MaterialTheme.
 */
class ThemeCatalog private constructor(
    private val themes: Map<String, ThemeDefinition>,
) {
    val definitions: List<ThemeDefinition> get() = themes.values.toList()

    fun byId(themeId: String): ThemeDefinition? = themes[themeId]

    /** Adds a validated theme. Built-in ids cannot be replaced or duplicated. */
    fun with(theme: ThemeDefinition): ThemeCatalog {
        ThemeValidator.requireValid(theme, existingIds = themes.keys)
        return ThemeCatalog(themes + (theme.themeId to theme))
    }

    /**
     * Resolves the effective theme. Unknown, disabled or incompatible custom ids
     * fall back to the requested built-in mode, never to a blank theme.
     */
    fun resolve(selection: ThemeSelection, systemDark: Boolean): ThemeDefinition {
        val custom = selection.themeId?.let(themes::get)
        if (custom != null &&
            custom.status == ThemeStatus.ENABLED &&
            ThemeValidator.validate(custom, existingIds = emptySet()).isEmpty()
        ) {
            return custom
        }
        val id = when (selection.mode) {
            ThemeMode.SIMPLE -> SIMPLE_ID
            ThemeMode.DARK -> DARK_ID
            ThemeMode.SYSTEM -> if (systemDark) DARK_ID else SIMPLE_ID
        }
        return themes[id] ?: requireNotNull(themes[SIMPLE_ID]) { "built-in simple theme missing" }
    }

    companion object {
        const val SIMPLE_ID: String = "openchat.simple"
        const val DARK_ID: String = "openchat.dark"

        val BuiltIn: ThemeCatalog = ThemeCatalog(
            listOf(simpleTheme(), darkTheme()).associateBy { it.themeId },
        )

        private fun simpleTheme() = ThemeDefinition(
            themeId = SIMPLE_ID,
            name = "简洁浅色",
            author = "openchat",
            version = 1,
            minAppVersion = 1,
            appearance = ThemeAppearance.LIGHT,
            tokens = DesignTokens(
                colors = ThemeColors(
                    primary = 0xFF2F5F8FL,
                    onPrimary = 0xFFFFFFFFL,
                    secondary = 0xFF4F6F52L,
                    background = 0xFFF7F8FAL,
                    surface = 0xFFFFFFFFL,
                    onBackground = 0xFF1B1E22L,
                ),
            ),
        )

        private fun darkTheme() = ThemeDefinition(
            themeId = DARK_ID,
            name = "深色",
            author = "openchat",
            version = 1,
            minAppVersion = 1,
            appearance = ThemeAppearance.DARK,
            tokens = DesignTokens(
                colors = ThemeColors(
                    primary = 0xFF9DC2EAL,
                    onPrimary = 0xFF102030L,
                    secondary = 0xFFA8C7ABL,
                    background = 0xFF121417L,
                    surface = 0xFF1B1E22L,
                    onBackground = 0xFFE6E9EDL,
                ),
            ),
        )
    }
}
