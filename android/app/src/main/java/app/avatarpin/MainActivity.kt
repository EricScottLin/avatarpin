package app.avatarpin

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.avatarpin.ui.AvatarPinTheme
import app.avatarpin.ui.EditorScreen
import app.avatarpin.ui.EditorViewModel

/**
 * 唯一入口。选择照片走系统照片选择器（[ActivityResultContracts.PickVisualMedia]），
 * **不申请任何相册/存储读权限**：用户选哪张，我们才拿得到那张，
 * 这也符合"离线、最小权限"的隐私设计（见 docs/PRIVACY.md）。
 *
 * 同时也支持相册"编辑/分享"入口传进来的 Uri（intent EXTRA_STREAM）。
 */
class MainActivity : ComponentActivity() {

    private val vm: EditorViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 相册"编辑/分享"进来的图片：直接打开
        val incoming = incomingUri(savedInstanceState)
        if (incoming != null) vm.open(incoming)
        setContent {
            AvatarPinTheme {
                Surface { EditorApp(vm) }
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        incomingUri(null)?.let(vm::open)
    }

    private fun incomingUri(savedInstanceState: Bundle?): Uri? {
        if (savedInstanceState != null) return null
        val intent = intent ?: return null
        if (intent.action != android.content.Intent.ACTION_EDIT && intent.action != android.content.Intent.ACTION_SEND) return null
        val uri = if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM) as? Uri
        } ?: intent.data
        return uri
    }
}

@Composable
private fun EditorApp(vm: EditorViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.open(uri)
    }
    val pickAvatar = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.useImageAsAvatar(uri)
    }
    EditorScreen(
        state = state,
        vm = vm,
        onPickPhoto = {
            pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        },
        onPickAvatar = {
            pickAvatar.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        },
    )
}
