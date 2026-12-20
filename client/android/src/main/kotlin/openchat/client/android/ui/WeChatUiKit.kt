package openchat.client.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import openchat.client.android.ui.theme.LocalThemeDefinition
import openchat.client.android.ui.theme.ThemeAppearance
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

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
    fun momentsBg(): Color = if (isDark()) Color(0xFF161616) else Color(0xFFFFFFFF)

    @Composable
    fun momentsCommentBg(): Color = if (isDark()) Color(0xFF232323) else Color(0xFFF7F7F7)

    @Composable
    fun weChatLinkBlue(): Color = if (isDark()) Color(0xFF7D90A9) else Color(0xFF576B95)

    @Composable
    fun topBarBg(): Color = if (isDark()) Color(0xFF161616) else Color(0xFFEDEDED)

    @Composable
    fun bottomBarBg(): Color = if (isDark()) Color(0xFF181818) else Color(0xFFF7F7F7)

    @Composable
    fun divider(): Color = if (isDark()) Color(0xFF2C2C2C) else Color(0xFFE5E5E5)

    @Composable
    fun textPrimary(): Color = if (isDark()) Color(0xFFF2F2F2) else Color(0xFF191919)

    @Composable
    fun textSecondary(): Color = if (isDark()) Color(0xFF9A9A9A) else Color(0xFF888888)

    @Composable
    fun selfBubble(): Color = if (isDark()) Color(0xFF2B6E46) else Color(0xFF95EC69)

    @Composable
    fun selfBubbleText(): Color = if (isDark()) Color(0xFFF2F2F2) else Color(0xFF111111)

    @Composable
    fun peerBubble(): Color = if (isDark()) Color(0xFF262626) else Color(0xFFFFFFFF)

    @Composable
    fun cardBorder(): Color = if (isDark()) Color(0xFF2E3238) else Color(0xFFE3E6EA)

    @Composable
    fun accentSoft(): Color = WeChatGreen.copy(alpha = if (isDark()) 0.18f else 0.11f)

    @Composable
    fun brandGradient(): Brush = Brush.linearGradient(
        colors = listOf(Color(0xFF07C160), Color(0xFF13987F)),
    )
}

internal val LocalMediaLoader = staticCompositionLocalOf<suspend (String) -> ImageBitmap?> {
    { null }
}

internal val LocalFullMediaLoader = staticCompositionLocalOf<suspend (String) -> ImageBitmap?> {
    { null }
}

private val AvatarGradientPalette = listOf(
    Color(0xFF13987F) to Color(0xFF0B6E5C),
    Color(0xFF3B82F6) to Color(0xFF1D4ED8),
    Color(0xFF06B6D4) to Color(0xFF0E7490),
    Color(0xFFF59E0B) to Color(0xFFD97706),
    Color(0xFF8B5CF6) to Color(0xFF6D28D9),
    Color(0xFFEC4899) to Color(0xFFBE185D),
    Color(0xFFEF4444) to Color(0xFFDC2626),
    Color(0xFF10B981) to Color(0xFF047857),
)

internal fun avatarGradientFor(seed: String): Pair<Color, Color> {
    val clean = seed.ifBlank { "openchat" }
    return AvatarGradientPalette[abs(clean.hashCode()) % AvatarGradientPalette.size]
}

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

internal fun formatAccountNo(accountNo: String?, accountId: String): String {
    val no = accountNo?.trim().orEmpty()
    return if (no.isNotEmpty()) no else shortAccountId(accountId)
}

internal fun formatDateTime(iso: String): String {
    val instant = runCatching { Instant.parse(iso) }.getOrNull() ?: return iso.take(16).replace("T", " ")
    val zone = ZoneId.systemDefault()
    val localTime = instant.atZone(zone)
    val localNow = Instant.now().atZone(zone)
    return if (localTime.year == localNow.year) {
        localTime.format(DateTimeFormatter.ofPattern("M月d日 HH:mm"))
    } else {
        localTime.format(DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm"))
    }
}

internal fun formatRelativeTime(iso: String): String {
    val instant = runCatching { Instant.parse(iso) }.getOrNull() ?: return iso.take(16).replace("T", " ")
    val now = Instant.now()
    val diff = Duration.between(instant, now)
    if (diff.isNegative) return formatDateTime(iso)
    val mins = diff.toMinutes()
    if (mins < 1) return "刚刚"
    if (mins < 60) return "${mins}分钟前"
    val hours = diff.toHours()
    val zone = ZoneId.systemDefault()
    val localTime = instant.atZone(zone)
    val localNow = now.atZone(zone)
    if (hours < 24 && localTime.toLocalDate() == localNow.toLocalDate()) {
        return "${hours}小时前"
    }
    if (localTime.toLocalDate() == localNow.toLocalDate().minusDays(1)) {
        return "昨天 " + localTime.format(DateTimeFormatter.ofPattern("HH:mm"))
    }
    return if (localTime.year == localNow.year) {
        localTime.format(DateTimeFormatter.ofPattern("M月d日 HH:mm"))
    } else {
        localTime.format(DateTimeFormatter.ofPattern("yyyy年M月d日"))
    }
}

@Composable
internal fun WeChatAvatar(
    seed: String,
    label: String,
    size: Dp = 44.dp,
    cornerRadius: Dp = 6.dp,
    badgeCount: String? = null,
    borderColor: Color? = null,
    avatarMediaId: String? = null,
    online: Boolean? = null,
) {
    val loader = LocalMediaLoader.current
    var bitmap by remember(avatarMediaId) { mutableStateOf<ImageBitmap?>(null) }
    if (!avatarMediaId.isNullOrBlank()) {
        LaunchedEffect(avatarMediaId) {
            bitmap = withContext(Dispatchers.IO) { runCatching { loader(avatarMediaId) }.getOrNull() }
        }
    }
    val grad = avatarGradientFor(seed)
    val initial = label.trim().let { text ->
        when {
            text.isEmpty() -> "星"
            isRawUuid(text) -> text.take(2).uppercase()
            else -> text.take(1).uppercase()
        }
    }
    val shape = RoundedCornerShape(cornerRadius)
    Box(modifier = Modifier.size(size)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(shape)
                .then(if (borderColor != null) Modifier.border(2.dp, borderColor, shape) else Modifier)
                .background(Brush.linearGradient(listOf(grad.first, grad.second))),
            contentAlignment = Alignment.Center,
        ) {
            val img = bitmap
            if (img != null) {
                Image(
                    bitmap = img,
                    contentDescription = label,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    text = initial,
                    color = Color.White,
                    fontSize = (size.value * 0.42f).sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        if (online == true) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(12.dp)
                    .clip(CircleShape)
                    .background(ImColors.cardBg())
                    .padding(2.dp)
                    .clip(CircleShape)
                    .background(ImColors.WeChatGreen),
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
internal fun RemoteMediaThumbnail(
    mediaId: String,
    modifier: Modifier = Modifier,
    previewable: Boolean = false,
) {
    val loader = LocalMediaLoader.current
    var bitmap by remember(mediaId) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(mediaId) { mutableStateOf(false) }
    var showPreview by remember(mediaId) { mutableStateOf(false) }

    LaunchedEffect(mediaId) {
        val loaded = withContext(Dispatchers.IO) { runCatching { loader(mediaId) }.getOrNull() }
        if (loaded != null) {
            bitmap = loaded
        } else {
            failed = true
        }
    }

    val img = bitmap
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(ImColors.momentsCommentBg())
            .then(
                if (previewable && img != null) {
                    Modifier.clickable { showPreview = true }
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (img != null) {
            Image(
                bitmap = img,
                contentDescription = "图片",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                text = if (failed) "图片" else "…",
                fontSize = 12.sp,
                color = ImColors.textSecondary(),
            )
        }
    }

    if (showPreview && img != null) {
        val fullLoader = LocalFullMediaLoader.current
        var fullBitmap by remember(mediaId) { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(mediaId, showPreview) {
            if (showPreview && fullBitmap == null) {
                fullBitmap = withContext(Dispatchers.IO) { runCatching { fullLoader(mediaId) }.getOrNull() }
            }
        }
        Dialog(
            onDismissRequest = { showPreview = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.94f))
                    .clickable { showPreview = false }
                    .padding(16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = fullBitmap ?: img,
                    contentDescription = "图片预览",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
                Text(
                    text = "轻触关闭",
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 12.sp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 16.dp),
                )
            }
        }
    }
}

/**
 * WeChat Moments starry cover header (matching WeChat Moments cover + overlapping avatar).
 */
@Composable
internal fun WeChatMomentsCover(
    displayName: String,
    accountId: String,
    avatarMediaId: String? = null,
    coverMediaId: String? = null,
    signature: String? = null,
    onRefresh: () -> Unit,
    onCompose: () -> Unit,
) {
    val feedBg = ImColors.momentsBg()
    val loader = LocalMediaLoader.current
    var coverBmp by remember(coverMediaId) { mutableStateOf<ImageBitmap?>(null) }
    if (!coverMediaId.isNullOrBlank()) {
        LaunchedEffect(coverMediaId) {
            coverBmp = withContext(Dispatchers.IO) { runCatching { loader(coverMediaId) }.getOrNull() }
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(feedBg)
            .height(272.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(244.dp)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0xFF070B1A),
                            Color(0xFF131E3A),
                            Color(0xFF1E2B48),
                            Color(0xFF0E131F),
                        ),
                    ),
                ),
        ) {
            val img = coverBmp
            if (img != null) {
                Image(
                    bitmap = img,
                    contentDescription = "朋友圈封面",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Black.copy(alpha = 0.25f),
                                    Color.Transparent,
                                    Color.Black.copy(alpha = 0.45f),
                                ),
                            ),
                        ),
                )
            } else {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val w = size.width
                    val h = size.height
                    for (i in 0 until 55) {
                        val sx = ((i * 73 + 19) % 100) / 100f * w
                        val sy = ((i * 41 + 11) % 85) / 100f * h
                        val r = if (i % 7 == 0) 2.2f else if (i % 3 == 0) 1.5f else 1.0f
                        val alpha = if (i % 5 == 0) 0.85f else 0.45f
                        drawCircle(
                            color = Color.White.copy(alpha = alpha),
                            radius = r,
                            center = Offset(sx, sy),
                        )
                        if (i % 6 == 0) {
                            drawLine(
                                color = Color(0xFFBFD9FF).copy(alpha = 0.22f),
                                start = Offset(sx, sy),
                                end = Offset(sx - 26f, sy + 18f),
                                strokeWidth = 1.2f,
                            )
                        }
                    }
                    val moonCenter = Offset(w * 0.79f, h * 0.26f)
                    drawCircle(color = Color(0xFFEAF2FF).copy(alpha = 0.78f), radius = 14f, center = moonCenter)
                    drawCircle(color = Color(0xFF111B35), radius = 12.5f, center = Offset(moonCenter.x - 5f, moonCenter.y - 2f))
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Black.copy(alpha = 0.34f), Color.Transparent),
                        ),
                    )
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "朋友圈",
                    color = Color.White.copy(alpha = 0.92f),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable(onClick = onRefresh),
                )
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onCompose),
                    contentAlignment = Alignment.Center,
                ) {
                    WeChatCameraIcon(tint = Color.White, size = 24.dp)
                }
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier.padding(bottom = 26.dp),
            ) {
                Text(
                    text = displayName,
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (!signature.isNullOrBlank()) {
                    Text(
                        text = signature,
                        color = Color.White.copy(alpha = 0.82f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            WeChatAvatar(
                seed = accountId,
                label = displayName,
                size = 66.dp,
                cornerRadius = 10.dp,
                borderColor = feedBg,
                avatarMediaId = avatarMediaId,
            )
        }
    }
}

@Composable
internal fun WeChatCameraIcon(tint: Color, size: Dp = 24.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        // Camera body
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.10f, h * 0.28f),
            size = Size(w * 0.80f, h * 0.56f),
            cornerRadius = CornerRadius(w * 0.14f, w * 0.14f),
        )
        // Top viewfinder bump
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.34f, h * 0.16f),
            size = Size(w * 0.32f, h * 0.16f),
            cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
        )
        // Lens cutout ring
        drawCircle(
            color = Color(0xFF111B35),
            radius = w * 0.17f,
            center = Offset(w * 0.50f, h * 0.56f),
        )
        drawCircle(
            color = tint,
            radius = w * 0.09f,
            center = Offset(w * 0.50f, h * 0.56f),
        )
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
                    val backColor = ImColors.textPrimary()
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onBack),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(modifier = Modifier.size(18.dp)) {
                            val p = Path().apply {
                                moveTo(size.width * 0.65f, size.height * 0.18f)
                                lineTo(size.width * 0.30f, size.height * 0.50f)
                                lineTo(size.width * 0.65f, size.height * 0.82f)
                            }
                            drawPath(
                                path = p,
                                color = backColor,
                                style = Stroke(width = 4.2f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                            )
                        }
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
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(0.5.dp, ImColors.cardBorder()),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(content = content)
    }
}

@Composable
internal fun WeChatCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = ImColors.cardBg(),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(0.5.dp, ImColors.cardBorder()),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

@Composable
internal fun WeChatSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        color = ImColors.textSecondary(),
        modifier = modifier.padding(horizontal = 4.dp, vertical = 2.dp),
    )
}

@Composable
internal fun WeChatSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String = "搜索",
    modifier: Modifier = Modifier,
) {
    val iconColor = ImColors.textSecondary()
    Surface(
        color = ImColors.cardBg(),
        shape = RoundedCornerShape(8.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Canvas(modifier = Modifier.size(16.dp)) {
                val r = size.minDimension * 0.34f
                val c = Offset(size.width * 0.42f, size.height * 0.42f)
                drawCircle(
                    color = iconColor,
                    radius = r,
                    center = c,
                    style = Stroke(width = 2.4f),
                )
                drawLine(
                    color = iconColor,
                    start = Offset(c.x + r * 0.72f, c.y + r * 0.72f),
                    end = Offset(size.width * 0.88f, size.height * 0.88f),
                    strokeWidth = 2.6f,
                    cap = StrokeCap.Round,
                )
            }
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = placeholder,
                        fontSize = 14.sp,
                        color = ImColors.textSecondary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = TextStyle(
                        fontSize = 14.sp,
                        color = ImColors.textPrimary(),
                    ),
                    cursorBrush = SolidColor(ImColors.WeChatGreen),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(ImColors.divider())
                        .clickable { onQueryChange("") },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "×",
                        fontSize = 13.sp,
                        color = ImColors.textSecondary(),
                    )
                }
            }
        }
    }
}

internal enum class ImMenuIconKind {
    ADD_FRIEND,
    GROUP,
    PROFILE,
    STATUS,
    AGENT,
    SERVER,
    PHONE_SERVER,
    THEME,
    DELETE,
}

@Composable
internal fun ImMenuIcon(
    kind: ImMenuIconKind,
    tint: Color = Color.White,
    size: Dp = 18.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = w * 0.11f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (kind) {
            ImMenuIconKind.ADD_FRIEND -> {
                drawCircle(color = tint, radius = w * 0.17f, center = Offset(w * 0.40f, h * 0.34f), style = stroke)
                val arc = Path().apply {
                    moveTo(w * 0.14f, h * 0.82f)
                    quadraticTo(w * 0.14f, h * 0.56f, w * 0.40f, h * 0.56f)
                    quadraticTo(w * 0.66f, h * 0.56f, w * 0.66f, h * 0.82f)
                }
                drawPath(path = arc, color = tint, style = stroke)
                drawLine(color = tint, start = Offset(w * 0.78f, h * 0.32f), end = Offset(w * 0.78f, h * 0.56f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(color = tint, start = Offset(w * 0.66f, h * 0.44f), end = Offset(w * 0.90f, h * 0.44f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            ImMenuIconKind.GROUP -> {
                drawCircle(color = tint, radius = w * 0.15f, center = Offset(w * 0.36f, h * 0.35f), style = stroke)
                drawCircle(color = tint, radius = w * 0.12f, center = Offset(w * 0.68f, h * 0.38f), style = stroke)
                val leftBody = Path().apply {
                    moveTo(w * 0.12f, h * 0.82f)
                    quadraticTo(w * 0.12f, h * 0.56f, w * 0.36f, h * 0.56f)
                    quadraticTo(w * 0.60f, h * 0.56f, w * 0.60f, h * 0.82f)
                }
                val rightBody = Path().apply {
                    moveTo(w * 0.64f, h * 0.58f)
                    quadraticTo(w * 0.86f, h * 0.58f, w * 0.88f, h * 0.82f)
                }
                drawPath(path = leftBody, color = tint, style = stroke)
                drawPath(path = rightBody, color = tint, style = stroke)
            }
            ImMenuIconKind.PROFILE -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.12f, h * 0.20f),
                    size = Size(w * 0.76f, h * 0.60f),
                    cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
                    style = stroke,
                )
                drawCircle(color = tint, radius = w * 0.10f, center = Offset(w * 0.34f, h * 0.48f), style = stroke)
                drawLine(color = tint, start = Offset(w * 0.54f, h * 0.40f), end = Offset(w * 0.76f, h * 0.40f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(color = tint, start = Offset(w * 0.54f, h * 0.58f), end = Offset(w * 0.72f, h * 0.58f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            ImMenuIconKind.STATUS -> {
                drawCircle(color = tint, radius = w * 0.15f, center = Offset(w * 0.50f, h * 0.50f))
                drawCircle(color = tint, radius = w * 0.36f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
            }
            ImMenuIconKind.AGENT -> {
                val star = Path().apply {
                    moveTo(w * 0.50f, h * 0.12f)
                    quadraticTo(w * 0.54f, h * 0.46f, w * 0.88f, h * 0.50f)
                    quadraticTo(w * 0.54f, h * 0.54f, w * 0.50f, h * 0.88f)
                    quadraticTo(w * 0.46f, h * 0.54f, w * 0.12f, h * 0.50f)
                    quadraticTo(w * 0.46f, h * 0.46f, w * 0.50f, h * 0.12f)
                    close()
                }
                drawPath(path = star, color = tint, style = stroke)
            }
            ImMenuIconKind.SERVER -> {
                drawRoundRect(color = tint, topLeft = Offset(w * 0.14f, h * 0.18f), size = Size(w * 0.72f, h * 0.26f), cornerRadius = CornerRadius(w * 0.08f, w * 0.08f), style = stroke)
                drawRoundRect(color = tint, topLeft = Offset(w * 0.14f, h * 0.56f), size = Size(w * 0.72f, h * 0.26f), cornerRadius = CornerRadius(w * 0.08f, w * 0.08f), style = stroke)
                drawCircle(color = tint, radius = w * 0.045f, center = Offset(w * 0.28f, h * 0.31f))
                drawCircle(color = tint, radius = w * 0.045f, center = Offset(w * 0.28f, h * 0.69f))
            }
            ImMenuIconKind.PHONE_SERVER -> {
                drawRoundRect(color = tint, topLeft = Offset(w * 0.26f, h * 0.12f), size = Size(w * 0.48f, h * 0.76f), cornerRadius = CornerRadius(w * 0.12f, w * 0.12f), style = stroke)
                drawCircle(color = tint, radius = w * 0.05f, center = Offset(w * 0.50f, h * 0.74f))
                drawLine(color = tint, start = Offset(w * 0.40f, h * 0.34f), end = Offset(w * 0.60f, h * 0.34f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(color = tint, start = Offset(w * 0.40f, h * 0.48f), end = Offset(w * 0.60f, h * 0.48f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            ImMenuIconKind.THEME -> {
                drawCircle(color = tint, radius = w * 0.18f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                for (k in 0 until 8) {
                    val rad = (k * 45.0) * PI / 180.0
                    val sx = w * 0.50f + (w * 0.29f * cos(rad)).toFloat()
                    val sy = h * 0.50f + (h * 0.29f * sin(rad)).toFloat()
                    val ex = w * 0.50f + (w * 0.38f * cos(rad)).toFloat()
                    val ey = h * 0.50f + (h * 0.38f * sin(rad)).toFloat()
                    drawLine(color = tint, start = Offset(sx, sy), end = Offset(ex, ey), strokeWidth = stroke.width, cap = StrokeCap.Round)
                }
            }
            ImMenuIconKind.DELETE -> {
                val shield = Path().apply {
                    moveTo(w * 0.50f, h * 0.14f)
                    lineTo(w * 0.82f, h * 0.28f)
                    lineTo(w * 0.80f, h * 0.54f)
                    quadraticTo(w * 0.76f, h * 0.76f, w * 0.50f, h * 0.88f)
                    quadraticTo(w * 0.24f, h * 0.76f, w * 0.20f, h * 0.54f)
                    lineTo(w * 0.18f, h * 0.28f)
                    close()
                }
                drawPath(path = shield, color = tint, style = stroke)
                drawLine(color = tint, start = Offset(w * 0.50f, h * 0.38f), end = Offset(w * 0.50f, h * 0.56f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawCircle(color = tint, radius = w * 0.045f, center = Offset(w * 0.50f, h * 0.67f))
            }
        }
    }
}

@Composable
internal fun OpenchatBrandLogo(size: Dp = 56.dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.28f))
            .background(Brush.linearGradient(listOf(Color(0xFF13987F), Color(0xFF07C160)))),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(size * 0.62f)) {
            val w = this.size.width
            val h = this.size.height
            drawOval(color = Color.White.copy(alpha = 0.94f), topLeft = Offset(w * 0.06f, h * 0.12f), size = Size(w * 0.76f, h * 0.64f))
            val tail = Path().apply {
                moveTo(w * 0.22f, h * 0.68f)
                lineTo(w * 0.12f, h * 0.90f)
                lineTo(w * 0.40f, h * 0.72f)
                close()
            }
            drawPath(path = tail, color = Color.White.copy(alpha = 0.94f))
            drawCircle(color = Color(0xFF13987F), radius = w * 0.065f, center = Offset(w * 0.30f, h * 0.44f))
            drawCircle(color = Color(0xFF13987F), radius = w * 0.065f, center = Offset(w * 0.44f, h * 0.44f))
            drawCircle(color = Color(0xFF13987F), radius = w * 0.065f, center = Offset(w * 0.58f, h * 0.44f))
        }
    }
}

@Composable
internal fun ImVoiceWaveIcon(tint: Color, playing: Boolean, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = w * 0.11f, cap = StrokeCap.Round)
        drawCircle(color = tint, radius = w * 0.08f, center = Offset(w * 0.24f, h * 0.50f))
        drawArc(
            color = tint,
            startAngle = -45f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(w * 0.16f, h * 0.26f),
            size = Size(w * 0.46f, h * 0.48f),
            style = stroke,
        )
        drawArc(
            color = tint.copy(alpha = if (playing) 1f else 0.72f),
            startAngle = -50f,
            sweepAngle = 100f,
            useCenter = false,
            topLeft = Offset(w * 0.16f, h * 0.12f),
            size = Size(w * 0.74f, h * 0.76f),
            style = stroke,
        )
    }
}

@Composable
internal fun ImToolTile(
    iconText: String,
    title: String,
    iconBg: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = ImColors.cardBg(),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(0.5.dp, ImColors.cardBorder()),
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (enabled) iconBg.copy(alpha = 0.14f) else ImColors.divider()),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = iconText,
                    color = if (enabled) iconBg else ImColors.textSecondary(),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = title,
                fontSize = 12.sp,
                color = if (enabled) ImColors.textPrimary() else ImColors.textSecondary(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun WeChatMenuRow(
    iconText: String,
    iconBg: Color,
    title: String,
    subtitle: String? = null,
    showDivider: Boolean = true,
    iconKind: ImMenuIconKind? = null,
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
                    .clip(RoundedCornerShape(9.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(iconBg, iconBg.copy(alpha = 0.84f)),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (iconKind != null) {
                    ImMenuIcon(kind = iconKind, tint = Color.White, size = 18.dp)
                } else {
                    Text(
                        text = iconText,
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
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
internal fun WeChatNavIcon(tabIndex: Int, selected: Boolean, tint: Color) {
    val stroke = Stroke(width = 3.4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    Canvas(modifier = Modifier.size(23.dp)) {
        val w = size.width
        val h = size.height
        when (tabIndex) {
            0 -> { // Speech bubble (消息)
                val oval = Size(w * 0.86f, h * 0.72f)
                val topLeft = Offset(w * 0.07f, h * 0.08f)
                val tail = Path().apply {
                    moveTo(w * 0.24f, h * 0.74f)
                    lineTo(w * 0.14f, h * 0.92f)
                    lineTo(w * 0.42f, h * 0.78f)
                    close()
                }
                if (selected) {
                    drawOval(color = tint, topLeft = topLeft, size = oval)
                    drawPath(path = tail, color = tint)
                    drawCircle(color = Color.White, radius = w * 0.055f, center = Offset(w * 0.37f, h * 0.44f))
                    drawCircle(color = Color.White, radius = w * 0.055f, center = Offset(w * 0.63f, h * 0.44f))
                } else {
                    drawOval(color = tint, topLeft = topLeft, size = oval, style = stroke)
                    drawPath(path = tail, color = tint, style = stroke)
                }
            }
            1 -> { // Contacts book (通讯录)
                val headCenter = Offset(w * 0.50f, h * 0.30f)
                val headR = w * 0.18f
                val body = Path().apply {
                    moveTo(w * 0.16f, h * 0.86f)
                    quadraticTo(w * 0.16f, h * 0.56f, w * 0.50f, h * 0.56f)
                    quadraticTo(w * 0.84f, h * 0.56f, w * 0.84f, h * 0.86f)
                    close()
                }
                if (selected) {
                    drawCircle(color = tint, radius = headR, center = headCenter)
                    drawPath(path = body, color = tint)
                } else {
                    drawCircle(color = tint, radius = headR, center = headCenter, style = stroke)
                    drawPath(path = body, color = tint, style = stroke)
                }
            }
            2 -> { // Moments iris ring (动态 / 朋友圈)
                val c = Offset(w * 0.50f, h * 0.50f)
                val r = w * 0.41f
                if (selected) {
                    drawCircle(color = tint, radius = r, center = c)
                    drawCircle(color = Color.White, radius = r * 0.34f, center = c)
                    for (k in 0 until 6) {
                        val rad = (k * 60.0) * PI / 180.0
                        val sx = c.x + (r * 0.34f * cos(rad)).toFloat()
                        val sy = c.y + (r * 0.34f * sin(rad)).toFloat()
                        val ex = c.x + (r * 0.96f * cos(rad + 0.38)).toFloat()
                        val ey = c.y + (r * 0.96f * sin(rad + 0.38)).toFloat()
                        drawLine(color = Color.White, start = Offset(sx, sy), end = Offset(ex, ey), strokeWidth = 2.6f)
                    }
                } else {
                    drawCircle(color = tint, radius = r, center = c, style = stroke)
                    drawCircle(color = tint, radius = r * 0.32f, center = c, style = stroke)
                    for (k in 0 until 6) {
                        val rad = (k * 60.0) * PI / 180.0
                        val sx = c.x + (r * 0.32f * cos(rad)).toFloat()
                        val sy = c.y + (r * 0.32f * sin(rad)).toFloat()
                        val ex = c.x + (r * 0.96f * cos(rad + 0.38)).toFloat()
                        val ey = c.y + (r * 0.96f * sin(rad + 0.38)).toFloat()
                        drawLine(color = tint, start = Offset(sx, sy), end = Offset(ex, ey), strokeWidth = 2.4f)
                    }
                }
            }
            else -> { // Me profile (我)
                val rect = Size(w * 0.78f, h * 0.78f)
                val tl = Offset(w * 0.11f, h * 0.11f)
                if (selected) {
                    drawRoundRect(color = tint, topLeft = tl, size = rect, cornerRadius = CornerRadius(w * 0.22f, w * 0.22f))
                    drawCircle(color = Color.White, radius = w * 0.13f, center = Offset(w * 0.50f, h * 0.38f))
                    drawArc(
                        color = Color.White,
                        startAngle = 200f,
                        sweepAngle = 140f,
                        useCenter = false,
                        topLeft = Offset(w * 0.26f, h * 0.54f),
                        size = Size(w * 0.48f, h * 0.36f),
                        style = Stroke(width = 3.8f, cap = StrokeCap.Round),
                    )
                } else {
                    drawRoundRect(
                        color = tint,
                        topLeft = tl,
                        size = rect,
                        cornerRadius = CornerRadius(w * 0.22f, w * 0.22f),
                        style = stroke,
                    )
                    drawCircle(color = tint, radius = w * 0.12f, center = Offset(w * 0.50f, h * 0.38f), style = stroke)
                    drawArc(
                        color = tint,
                        startAngle = 200f,
                        sweepAngle = 140f,
                        useCenter = false,
                        topLeft = Offset(w * 0.27f, h * 0.55f),
                        size = Size(w * 0.46f, h * 0.32f),
                        style = stroke,
                    )
                }
            }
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
        Pair("消息", unreadTotal.takeIf { it > 0 }?.let { if (it > 99) "99+" else "$it" }),
        Pair("通讯录", null),
        Pair("朋友圈", null),
        Pair("我", null),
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
                    .height(58.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEachIndexed { index, (label, badge) ->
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
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (selected) ImColors.accentSoft() else Color.Transparent)
                                    .padding(horizontal = 12.dp, vertical = 3.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                WeChatNavIcon(tabIndex = index, selected = selected, tint = tint)
                                if (badge != null) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .offset(x = 8.dp, y = (-3).dp)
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
                                fontSize = 10.sp,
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
