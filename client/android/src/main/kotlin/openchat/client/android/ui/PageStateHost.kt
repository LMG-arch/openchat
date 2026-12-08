package openchat.client.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import openchat.client.android.core.UiState

/**
 * Renders every appendix-G state exactly once. Screens never need their own
 * empty/failure/offline fallbacks, so a blank page is not reachable.
 */
@Composable
fun <T> PageStateHost(
    state: UiState<T>,
    modifier: Modifier = Modifier,
    emptyText: String = "暂无内容",
    onRetry: (() -> Unit)? = null,
    content: @Composable (T) -> Unit,
) {
    when (state) {
        is UiState.Loading -> Centered(modifier) {
            CircularProgressIndicator(
                color = ImColors.WeChatGreen,
                strokeWidth = 2.5.dp,
                modifier = Modifier.size(28.dp),
            )
            Text("加载中…", fontSize = 13.sp, color = ImColors.textSecondary())
        }
        is UiState.Content -> content(state.value)
        is UiState.Empty -> Centered(modifier) {
            StateGlyph(tint = ImColors.textSecondary(), kind = StateGlyphKind.EMPTY)
            Text(
                emptyText,
                fontSize = 14.sp,
                color = ImColors.textSecondary(),
                textAlign = TextAlign.Center,
            )
        }
        is UiState.Failure -> Centered(modifier) {
            StateGlyph(tint = ImColors.DangerRed, kind = StateGlyphKind.ERROR)
            Text(
                "操作未完成",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = ImColors.textPrimary(),
            )
            Text(
                state.message,
                fontSize = 13.sp,
                color = ImColors.textSecondary(),
                textAlign = TextAlign.Center,
            )
            if (!state.code.isNullOrBlank()) {
                Text(
                    "错误码：${state.code}",
                    fontSize = 12.sp,
                    color = ImColors.textSecondary(),
                )
            }
            RetryButton(onRetry)
        }
        is UiState.Offline -> Centered(modifier) {
            StateGlyph(tint = ImColors.WarnAmber, kind = StateGlyphKind.OFFLINE)
            Text(
                "网络不可用",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = ImColors.textPrimary(),
            )
            Text(
                state.message,
                fontSize = 13.sp,
                color = ImColors.textSecondary(),
                textAlign = TextAlign.Center,
            )
            RetryButton(onRetry)
        }
        is UiState.PermissionDenied -> Centered(modifier) {
            StateGlyph(tint = ImColors.DangerRed, kind = StateGlyphKind.LOCKED)
            Text(
                "没有访问权限",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = ImColors.textPrimary(),
            )
            Text(
                "当前账号无权执行该操作，或会话已过期，请重新登录。",
                fontSize = 13.sp,
                color = ImColors.textSecondary(),
                textAlign = TextAlign.Center,
            )
        }
    }
}

private enum class StateGlyphKind { EMPTY, ERROR, OFFLINE, LOCKED }

@Composable
private fun StateGlyph(tint: Color, kind: StateGlyphKind) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.12f)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(24.dp)) {
            val w = size.width
            val h = size.height
            val stroke = Stroke(width = 3.2f, cap = StrokeCap.Round)
            when (kind) {
                StateGlyphKind.EMPTY -> {
                    drawOval(
                        color = tint,
                        topLeft = Offset(w * 0.12f, h * 0.18f),
                        size = Size(w * 0.76f, h * 0.58f),
                        style = stroke,
                    )
                    drawCircle(color = tint, radius = w * 0.05f, center = Offset(w * 0.36f, h * 0.47f))
                    drawCircle(color = tint, radius = w * 0.05f, center = Offset(w * 0.50f, h * 0.47f))
                    drawCircle(color = tint, radius = w * 0.05f, center = Offset(w * 0.64f, h * 0.47f))
                }
                StateGlyphKind.ERROR, StateGlyphKind.OFFLINE -> {
                    drawCircle(color = tint, radius = w * 0.38f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                    drawLine(
                        color = tint,
                        start = Offset(w * 0.50f, h * 0.30f),
                        end = Offset(w * 0.50f, h * 0.55f),
                        strokeWidth = 3.4f,
                        cap = StrokeCap.Round,
                    )
                    drawCircle(color = tint, radius = w * 0.055f, center = Offset(w * 0.50f, h * 0.69f))
                }
                StateGlyphKind.LOCKED -> {
                    drawArc(
                        color = tint,
                        startAngle = 180f,
                        sweepAngle = 180f,
                        useCenter = false,
                        topLeft = Offset(w * 0.28f, h * 0.14f),
                        size = Size(w * 0.44f, h * 0.38f),
                        style = stroke,
                    )
                    drawRect(
                        color = tint,
                        topLeft = Offset(w * 0.20f, h * 0.44f),
                        size = Size(w * 0.60f, h * 0.40f),
                        style = stroke,
                    )
                }
            }
        }
    }
}

@Composable
private fun Centered(modifier: Modifier, content: @Composable () -> Unit) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
    ) {
        content()
    }
}

@Composable
private fun RetryButton(onRetry: (() -> Unit)?) {
    if (onRetry != null) {
        Button(
            onClick = onRetry,
            colors = ButtonDefaults.buttonColors(containerColor = ImColors.WeChatGreen),
            shape = RoundedCornerShape(10.dp),
        ) { Text("重试", color = Color.White) }
    }
}
