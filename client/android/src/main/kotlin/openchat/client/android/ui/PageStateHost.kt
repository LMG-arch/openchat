package openchat.client.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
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
            CircularProgressIndicator()
            Text("加载中…", style = MaterialTheme.typography.bodyMedium)
        }
        is UiState.Content -> content(state.value)
        is UiState.Empty -> Centered(modifier) { Text(emptyText, textAlign = TextAlign.Center) }
        is UiState.Failure -> Centered(modifier) {
            Text("操作未完成", style = MaterialTheme.typography.titleMedium)
            Text(state.message, textAlign = TextAlign.Center)
            if (!state.code.isNullOrBlank()) {
                Text("错误码：${state.code}", style = MaterialTheme.typography.bodySmall)
            }
            RetryButton(onRetry)
        }
        is UiState.Offline -> Centered(modifier) {
            Text("网络不可用", style = MaterialTheme.typography.titleMedium)
            Text(state.message, textAlign = TextAlign.Center)
            RetryButton(onRetry)
        }
        is UiState.PermissionDenied -> Centered(modifier) {
            Text("没有访问权限", style = MaterialTheme.typography.titleMedium)
            Text("当前账号无权执行该操作，或会话已过期，请重新登录。", textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun Centered(modifier: Modifier, content: @Composable () -> Unit) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        content()
    }
}

@Composable
private fun RetryButton(onRetry: (() -> Unit)?) {
    if (onRetry != null) {
        Button(onClick = onRetry) { Text("重试") }
    }
}
