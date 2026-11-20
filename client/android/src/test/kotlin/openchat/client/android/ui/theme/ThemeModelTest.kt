package openchat.client.android.ui.theme

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ThemeModelTest {
    private fun theme(
        id: String = "custom.ocean",
        apiVersion: Int = THEME_INTERFACE_VERSION,
        minAppVersion: Int = 1,
        maxAppVersion: Int? = null,
        name: String = "海洋",
        resources: List<ThemeResourceRef> = emptyList(),
    ) = ThemeDefinition(
        apiVersion = apiVersion,
        themeId = id,
        name = name,
        author = "tester",
        version = 1,
        minAppVersion = minAppVersion,
        maxAppVersion = maxAppVersion,
        appearance = ThemeAppearance.LIGHT,
        tokens = DesignTokens(
            colors = ThemeColors(
                primary = 0xFF102030L,
                onPrimary = 0xFFFFFFFFL,
                secondary = 0xFF203040L,
                background = 0xFFF0F1F2L,
                surface = 0xFFFFFFFFL,
                onBackground = 0xFF101010L,
            ),
        ),
        resources = resources,
    )

    // ------------------------------------------------------------ catalog

    @Test
    fun `built-in catalog exposes simple and dark themes`() {
        val catalog = ThemeCatalog.BuiltIn
        catalog.byId(ThemeCatalog.SIMPLE_ID)?.appearance shouldBe ThemeAppearance.LIGHT
        catalog.byId(ThemeCatalog.DARK_ID)?.appearance shouldBe ThemeAppearance.DARK
    }

    @Test
    fun `simple and dark modes resolve their own themes`() {
        val catalog = ThemeCatalog.BuiltIn
        catalog.resolve(ThemeSelection(ThemeMode.SIMPLE), systemDark = true).themeId shouldBe
            ThemeCatalog.SIMPLE_ID
        catalog.resolve(ThemeSelection(ThemeMode.DARK), systemDark = false).themeId shouldBe
            ThemeCatalog.DARK_ID
    }

    @Test
    fun `system mode follows the operating system setting`() {
        val catalog = ThemeCatalog.BuiltIn
        catalog.resolve(ThemeSelection(ThemeMode.SYSTEM), systemDark = true).themeId shouldBe
            ThemeCatalog.DARK_ID
        catalog.resolve(ThemeSelection(ThemeMode.SYSTEM), systemDark = false).themeId shouldBe
            ThemeCatalog.SIMPLE_ID
    }

    @Test
    fun `unknown custom theme id falls back to the selected mode`() {
        val resolved = ThemeCatalog.BuiltIn.resolve(
            ThemeSelection(mode = ThemeMode.DARK, themeId = "missing.theme"),
            systemDark = false,
        )
        resolved.themeId shouldBe ThemeCatalog.DARK_ID
    }

    /**
     * DoD: adding a legal theme requires no business page change. The catalog
     * grows by data only; resolution returns the new theme unchanged.
     */
    @Test
    fun `a legal theme can be added without touching business pages`() {
        val ocean = theme()
        val catalog = ThemeCatalog.BuiltIn.with(ocean)
        catalog.definitions.map { it.themeId } shouldContain ocean.themeId
        catalog.resolve(
            ThemeSelection(mode = ThemeMode.SIMPLE, themeId = ocean.themeId),
            systemDark = false,
        ) shouldBe ocean
    }

    @Test
    fun `disabled custom theme is ignored`() {
        val catalog = ThemeCatalog.BuiltIn.with(
            theme().copy(status = ThemeStatus.DISABLED),
        )
        catalog.resolve(
            ThemeSelection(mode = ThemeMode.SIMPLE, themeId = "custom.ocean"),
            systemDark = false,
        ).themeId shouldBe ThemeCatalog.SIMPLE_ID
    }

    @Test
    fun `built-in theme ids cannot be replaced`() {
        val overwrite = theme(id = ThemeCatalog.SIMPLE_ID, name = "伪装简洁")
        shouldThrow<ThemeValidationException> { ThemeCatalog.BuiltIn.with(overwrite) }
    }

    // ------------------------------------------------------------ validator

    @Test
    fun `default interface version is embedded in every definition`() {
        theme().apiVersion shouldBe THEME_INTERFACE_VERSION
        ThemeDefinition(
            themeId = "custom.min",
            name = "最小",
            author = "tester",
            tokens = theme().tokens,
        ).apiVersion shouldBe THEME_INTERFACE_VERSION
    }

    @Test
    fun `unsupported interface version is rejected`() {
        ThemeValidator.validate(theme(apiVersion = THEME_INTERFACE_VERSION + 1))
            .any { it.contains("interface version") } shouldBe true
    }

    @Test
    fun `incompatible application version is rejected`() {
        ThemeValidator.validate(theme(minAppVersion = CLIENT_APP_VERSION_CODE + 1))
            .any { it.contains("not compatible") } shouldBe true
        ThemeValidator.validate(theme(maxAppVersion = 0))
            .any { it.contains("maxAppVersion") } shouldBe true
    }

    @Test
    fun `parent-relative or absolute resource paths are rejected`() {
        listOf("../secret.png", "/data/local/icon.png", "icons\\evil.png").forEach { path ->
            val problems = ThemeValidator.validate(
                theme(
                    resources = listOf(
                        ThemeResourceRef(ThemeResourceKind.ICON, "icon", path, 128),
                    ),
                ),
            )
            problems.any { it.contains("safe relative path") } shouldBe true
        }
    }

    @Test
    fun `executable and unknown resource types are rejected`() {
        val problems = ThemeValidator.validate(
            theme(
                resources = listOf(
                    ThemeResourceRef(ThemeResourceKind.IMAGE, "bang", "images/bang.sh", 128),
                ),
            ),
        )
        problems.any { it.contains("must use one of") } shouldBe true
    }

    @Test
    fun `resource size limits are enforced per file and in total`() {
        val oversized = ThemeValidator.validate(
            theme(
                resources = listOf(
                    ThemeResourceRef(
                        ThemeResourceKind.IMAGE,
                        "huge",
                        "images/huge.png",
                        ThemeValidator.MAX_RESOURCE_BYTES + 1,
                    ),
                ),
            ),
        )
        oversized.any { it.contains("per-file size limit") } shouldBe true

        val perFile = ThemeValidator.MAX_RESOURCE_BYTES
        val tooManyBytes = ThemeValidator.validate(
            theme(
                resources = (1..5).map { index ->
                    ThemeResourceRef(
                        ThemeResourceKind.IMAGE,
                        "img$index",
                        "images/img$index.png",
                        perFile,
                    )
                },
            ),
        )
        tooManyBytes.any { it.contains("total size limit") } shouldBe true
    }

    @Test
    fun `duplicate resource paths are rejected`() {
        val problems = ThemeValidator.validate(
            theme(
                resources = listOf(
                    ThemeResourceRef(ThemeResourceKind.ICON, "one", "icons/a.png", 128),
                    ThemeResourceRef(ThemeResourceKind.ICON, "two", "icons/a.png", 128),
                ),
            ),
        )
        problems.any { it.contains("duplicate resource path") } shouldBe true
    }

    @Test
    fun `token ranges are bounded`() {
        val bad = theme().copy(
            tokens = theme().tokens.copy(
                typography = ThemeTypography(fontScale = 9f),
                spacing = ThemeSpacing(baseDp = -1, sectionDp = 500),
                shape = ThemeShape(cornerRadiusDp = 200),
            ),
        )
        val problems = ThemeValidator.validate(bad)
        problems.any { it.contains("fontScale") } shouldBe true
        problems.any { it.contains("baseDp") } shouldBe true
        problems.any { it.contains("sectionDp") } shouldBe true
        problems.any { it.contains("cornerRadiusDp") } shouldBe true
    }

    @Test
    fun `valid theme passes and requireValid returns it`() {
        val legal = theme(
            resources = listOf(
                ThemeResourceRef(ThemeResourceKind.ICON, "logo", "icons/logo.png", 512),
                ThemeResourceRef(ThemeResourceKind.FONT, "body", "fonts/body.ttf", 4096),
            ),
        )
        ThemeValidator.validate(legal) shouldBe emptyList()
        ThemeValidator.requireValid(legal) shouldBe legal
    }
}
