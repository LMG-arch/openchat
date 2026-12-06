package openchat.core.servermeta

import openchat.contracts.OpenchatJson
import openchat.contracts.model.AnnouncementLevel
import openchat.contracts.model.ClientDisplayConfig
import openchat.contracts.model.ClientDisplayConfigPatchRequest
import openchat.contracts.model.ClientFontSize
import openchat.contracts.model.ClientSkin
import openchat.contracts.model.ClientTheme
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * 前端展示与内容实时控制配置存储（D-A-542 / CHG-029）。
 *
 * 持久化位置：`OCH_DATA_DIR/settings/frontend-control.json`（`settings/` 已列为 DataRoot
 * 官方固定子目录，规格 10.16.3），零数据库迁移变动并天然纳入平台全量备份。
 */
class FrontendControlStore(
    private val filePath: Path,
    defaultSiteTitle: String,
) {
    private val lock = ReentrantReadWriteLock()
    private val defaults = defaultConfig(defaultSiteTitle)

    @Volatile
    private var cached: ClientDisplayConfig = loadOrDefault()

    fun current(): ClientDisplayConfig = lock.read { cached }

    fun patch(request: ClientDisplayConfigPatchRequest): Pair<ClientDisplayConfig, List<String>> = lock.write {
        val currentVal = cached
        val changedFields = mutableListOf<String>()
        var next = currentVal

        request.siteTitle?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 64) {
                throw FrontendControlValidationException("site_title 长度必须在 1 到 64 之间（OCH-1007）")
            }
            next = next.copy(siteTitle = trimmed)
            changedFields.add("site_title")
        }
        request.loginSubtitle?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.length > 160) {
                throw FrontendControlValidationException("login_subtitle 长度不能超过 160（OCH-1007）")
            }
            next = next.copy(loginSubtitle = trimmed)
            changedFields.add("login_subtitle")
        }
        request.welcomeMessage?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.length > 240) {
                throw FrontendControlValidationException("welcome_message 长度不能超过 240（OCH-1007）")
            }
            next = next.copy(welcomeMessage = trimmed)
            changedFields.add("welcome_message")
        }
        request.registrationNotice?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.length > 240) {
                throw FrontendControlValidationException("registration_notice 长度不能超过 240（OCH-1007）")
            }
            next = next.copy(registrationNotice = trimmed)
            changedFields.add("registration_notice")
        }
        request.announcementEnabled?.let { enabled ->
            next = next.copy(announcementEnabled = enabled)
            changedFields.add("announcement_enabled")
        }
        request.announcementText?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.length > 500) {
                throw FrontendControlValidationException("announcement_text 长度不能超过 500（OCH-1007）")
            }
            next = next.copy(announcementText = trimmed)
            changedFields.add("announcement_text")
        }
        request.announcementLevel?.let { level ->
            next = next.copy(announcementLevel = level)
            changedFields.add("announcement_level")
        }
        request.defaultSkin?.let { skin ->
            next = next.copy(defaultSkin = skin)
            changedFields.add("default_skin")
        }
        request.defaultTheme?.let { theme ->
            next = next.copy(defaultTheme = theme)
            changedFields.add("default_theme")
        }
        request.showMoments?.let { v ->
            next = next.copy(showMoments = v)
            changedFields.add("show_moments")
        }
        request.showGroups?.let { v ->
            next = next.copy(showGroups = v)
            changedFields.add("show_groups")
        }
        request.allowImageUpload?.let { v ->
            next = next.copy(allowImageUpload = v)
            changedFields.add("allow_image_upload")
        }
        request.allowVoiceUpload?.let { v ->
            next = next.copy(allowVoiceUpload = v)
            changedFields.add("allow_voice_upload")
        }
        request.showConsoleEntry?.let { v ->
            next = next.copy(showConsoleEntry = v)
            changedFields.add("show_console_entry")
        }
        request.maintenanceMode?.let { v ->
            next = next.copy(maintenanceMode = v)
            changedFields.add("maintenance_mode")
        }
        request.maintenanceMessage?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.length > 300) {
                throw FrontendControlValidationException("maintenance_message 长度不能超过 300（OCH-1007）")
            }
            next = next.copy(maintenanceMessage = trimmed)
            changedFields.add("maintenance_message")
        }
        request.allowRegistration?.let { v ->
            next = next.copy(allowRegistration = v)
            changedFields.add("allow_registration")
        }
        request.showContacts?.let { v ->
            next = next.copy(showContacts = v)
            changedFields.add("show_contacts")
        }
        request.showQuickReplies?.let { v ->
            next = next.copy(showQuickReplies = v)
            changedFields.add("show_quick_replies")
        }
        request.showStickers?.let { v ->
            next = next.copy(showStickers = v)
            changedFields.add("show_stickers")
        }
        request.allowMessageExport?.let { v ->
            next = next.copy(allowMessageExport = v)
            changedFields.add("allow_message_export")
        }
        request.defaultFontSize?.let { size ->
            next = next.copy(defaultFontSize = size)
            changedFields.add("default_font_size")
        }
        request.customFooterText?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.length > 160) {
                throw FrontendControlValidationException("custom_footer_text 长度不能超过 160（OCH-1007）")
            }
            next = next.copy(customFooterText = trimmed)
            changedFields.add("custom_footer_text")
        }
        request.presetQuickReplies?.let { rawList ->
            val cleaned = rawList.map { it.trim() }
            if (cleaned.size > 20) {
                throw FrontendControlValidationException("preset_quick_replies 最多允许 20 条（OCH-1007）")
            }
            for (item in cleaned) {
                if (item.isEmpty() || item.length > 80) {
                    throw FrontendControlValidationException("每条 preset_quick_replies 长度必须在 1 到 80 之间（OCH-1007）")
                }
            }
            next = next.copy(presetQuickReplies = cleaned)
            changedFields.add("preset_quick_replies")
        }

        val normalized = normalize(next)
        writeAtomically(normalized)
        cached = normalized
        normalized to changedFields
    }

    private fun loadOrDefault(): ClientDisplayConfig {
        if (!Files.exists(filePath)) return defaults
        return try {
            val raw = Files.readString(filePath, Charsets.UTF_8)
            val decoded = OpenchatJson.decodeFromString(ClientDisplayConfig.serializer(), raw)
            normalize(decoded)
        } catch (_: Exception) {
            defaults
        }
    }

    /** 兼容旧版 settings/frontend-control.json：缺失 CHG-030 可选字段时自动回落至安全默认值。 */
    private fun normalize(raw: ClientDisplayConfig): ClientDisplayConfig = raw.copy(
        maintenanceMode = raw.maintenanceMode ?: false,
        maintenanceMessage = raw.maintenanceMessage ?: "",
        allowRegistration = raw.allowRegistration ?: true,
        showContacts = raw.showContacts ?: true,
        showQuickReplies = raw.showQuickReplies ?: true,
        showStickers = raw.showStickers ?: true,
        allowMessageExport = raw.allowMessageExport ?: true,
        defaultFontSize = raw.defaultFontSize ?: ClientFontSize.NORMAL,
        customFooterText = raw.customFooterText ?: "",
        presetQuickReplies = raw.presetQuickReplies.take(20),
    )

    private fun writeAtomically(config: ClientDisplayConfig) {
        val parent = filePath.parent
        if (parent != null) Files.createDirectories(parent)
        val tmp = filePath.resolveSibling("${filePath.fileName}.tmp")
        val encoded = OpenchatJson.encodeToString(ClientDisplayConfig.serializer(), config)
        Files.writeString(tmp, encoded, Charsets.UTF_8)
        try {
            Files.move(tmp, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp, filePath, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        fun defaultConfig(siteTitle: String): ClientDisplayConfig = ClientDisplayConfig(
            siteTitle = siteTitle.trim().take(64).ifEmpty { "星语 openchat" },
            loginSubtitle = "私有可控的星语即时通讯与 AI Agent 协作空间",
            welcomeMessage = "欢迎回到星语，选择左侧会话开始实时协作与沟通。",
            registrationNotice = "本服务器为独立自部署实例，账号、聊天记录与媒体资产仅保存在本实例数据目录中。",
            announcementEnabled = false,
            announcementText = "",
            announcementLevel = AnnouncementLevel.INFO,
            defaultSkin = ClientSkin.EMERALD,
            defaultTheme = ClientTheme.LIGHT,
            showMoments = true,
            showGroups = true,
            allowImageUpload = true,
            allowVoiceUpload = true,
            showConsoleEntry = true,
            maintenanceMode = false,
            maintenanceMessage = "",
            allowRegistration = true,
            showContacts = true,
            showQuickReplies = true,
            showStickers = true,
            allowMessageExport = true,
            defaultFontSize = ClientFontSize.NORMAL,
            customFooterText = "",
            presetQuickReplies = emptyList(),
        )
    }
}

class FrontendControlValidationException(message: String) : IllegalArgumentException(message)
