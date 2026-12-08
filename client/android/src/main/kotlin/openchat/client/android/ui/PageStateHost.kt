package openchat.client.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
            Text(
                emptyText,
                fontSize = 14.sp,
                color = ImColors.textSecondary(),
                textAlign = TextAlign.Center,
            )
        }
        is UiState.Failure -> Centered(modifier) {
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
