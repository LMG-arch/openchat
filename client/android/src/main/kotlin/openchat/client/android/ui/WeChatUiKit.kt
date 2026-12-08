package openchat.client.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import openchat.client.android.ui.theme.LocalThemeDefinition
import openchat.client.android.ui.theme.ThemeAppearance
import kotlin.math.abs

/**
 * WeChat / QQ inspired visual tokens layered on top of OpenchatTheme's
 * light / dark appearance so business pages stay clean and cohesive.
 */
internal object ImColors {
    val WeChatGreen = Color(0xFF07C160)
    val QqBlue = Color(0xFF1677FF)
    val DangerRed = Color(0xFFFA5151)
    val WarnAmber = Color(0xFFFA9D3B)
    val TealAccent = Color(0xFF10AEFF)
    val PurpleAccent = Color(0xFF6467F0)

    @Composable
    fun isDark(): Boolean = LocalThemeDefinition.current.appearance == ThemeAppearance.DARK

    @Composable
    fun pageBg(): Color = if (isDark()) Color(0xFF111111) else Color(0xFFEDEDED)

    @Composable
    fun cardBg(): Color = if (isDark()) Color(0xFF1E1E1E) else Color(0xFFFFFFFF)

    @Composable
    fun topBarBg(): Color = if (isDark()) Color(0xFF161616) else Color(0xFFEDEDED)

    @Composable
    fun bottomBarBg(): Color = if (isDark()) Color(0xFF181818) else Color(0xFFF7F7F7)

    @Composable
    fun divider(): Color = if (isDark()) Color(0xFF2C2C2C) else Color(0xFFE5E5E5)

    @Composable
    fun textPrimary(): Color = if (isDark()) Color(0xFFF2F2F2) else Color(0xFF191919)

    @Composable
    fun textSecondary(): Color = if (isDark()) Color(0xFF9A9A9A) else Color(0xFF7F7F7F)

    @Composable
    fun selfBubble(): Color = if (isDark()) Color(0xFF2B6E46) else Color(0xFF95EC69)

    @Composable
    fun selfBubbleText(): Color = if (isDark()) Color(0xFFF2F2F2) else Color(0xFF111111)

    @Composable
    fun peerBubble(): Color = if (isDark()) Color(0xFF262626) else Color(0xFFFFFFFF)

    @Composable
    fun inputBg(): Color = if (isDark()) Color(0xFF262626) else Color(0xFFFFFFFF)
}

private val AvatarPalette = listOf(
    Color(0xFF07C160),
    Color(0xFF1677FF),
    Color(0xFF10AEFF),
    Color(0xFFFA9D3B),
    Color(0xFF6467F0),
    Color(0xFF2782D7),
    Color(0xFFE65C5C),
    Color(0xFF00A870),
)

private val UuidPattern = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

internal fun isRawUuid(value: String): Boolean = UuidPattern.matches(value.trim())

internal fun friendlyAccountTitle(displayName: String?, accountId: String): String {
    val clean = displayName?.trim().orEmpty()
    if (clean.isNotEmpty() && !isRawUuid(clean)) return clean
    val shortId = accountId.take(8)
    return if (shortId.isNotEmpty()) "星语用户 $shortId" else "星语用户"
}

internal fun shortAccountId(accountId: String): String {
    val clean = accountId.trim()
    return if (clean.length > 16) "${clean.take(8)}…${clean.takeLast(4)}" else clean
}

@Composable
internal fun WeChatAvatar(
    seed: String,
    label: String,
    size: Dp = 44.dp,
    cornerRadius: Dp = 8.dp,
    badgeCount: String? = null,
) {
    val color = AvatarPalette[abs(seed.hashCode()) % AvatarPalette.size]
    val initial = label.trim().let { text ->
        when {
            text.isEmpty() -> "星"
            isRawUuid(text) -> text.take(2).uppercase()
            else -> text.take(1).uppercase()
        }
    }
    Box(modifier = Modifier.size(size)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(cornerRadius))
                .background(color),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = initial,
                color = Color.White,
                fontSize = (size.value * 0.42f).sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        if (!badgeCount.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .clip(CircleShape)
                    .background(ImColors.DangerRed)
                    .padding(horizontal = 5.dp, vertical = 1.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = badgeCount,
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
internal fun WeChatTopBar(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Surface(
        color = ImColors.topBarBg(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .height(52.dp)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onBack != null) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onBack),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "‹",
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Normal,
                            color = ImColors.textPrimary(),
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ImColors.textPrimary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            fontSize = 11.sp,
                            color = ImColors.textSecondary(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    content = actions,
                )
            }
            HorizontalDivider(thickness = 0.5.dp, color = ImColors.divider())
        }
    }
}

@Composable
internal fun WeChatSectionCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = ImColors.cardBg(),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(content = content)
    }
}

@Composable
internal fun WeChatMenuRow(
    iconText: String,
    iconBg: Color,
    title: String,
    subtitle: String? = null,
    showDivider: Boolean = true,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ImColors.cardBg())
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(iconBg),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = iconText,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    color = ImColors.textPrimary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        fontSize = 12.sp,
                        color = ImColors.textSecondary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                text = "›",
                fontSize = 20.sp,
                color = ImColors.textSecondary(),
            )
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(start = 62.dp),
                thickness = 0.5.dp,
                color = ImColors.divider(),
            )
        }
    }
}

@Composable
internal fun WeChatBottomNavBar(
    selectedTab: Int,
    unreadTotal: Int,
    onSelect: (Int) -> Unit,
) {
    val tabs = listOf(
        Triple("消息", "聊", unreadTotal.takeIf { it > 0 }?.let { if (it > 99) "99+" else "$it" }),
        Triple("通讯录", "友", null),
        Triple("动态", "圈", null),
        Triple("我", "我", null),
    )
    Surface(
        color = ImColors.bottomBarBg(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            HorizontalDivider(thickness = 0.5.dp, color = ImColors.divider())
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .height(56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEachIndexed { index, (label, glyph, badge) ->
                    val selected = index == selectedTab
                    val tint = if (selected) ImColors.WeChatGreen else ImColors.textSecondary()
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize()
                            .clickable { onSelect(index) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Box {
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(
                                            if (selected) ImColors.WeChatGreen.copy(alpha = 0.14f)
                                            else Color.Transparent,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = glyph,
                                        fontSize = 14.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = tint,
                                    )
                                }
                                if (badge != null) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .clip(CircleShape)
                                            .background(ImColors.DangerRed)
                                            .padding(horizontal = 4.dp),
                                    ) {
                                        Text(
                                            text = badge,
                                            color = Color.White,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                }
                            }
                            Text(
                                text = label,
                                fontSize = 11.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = tint,
                            )
                        }
                    }
                }
            }
        }
    }
}
