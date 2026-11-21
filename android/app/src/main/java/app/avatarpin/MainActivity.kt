package app.avatarpin

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import app.avatarpin.ui.AvatarPinTheme

/** 临时占位：真正的编辑器界面在 ui/EditorScreen.kt。 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AvatarPinTheme {
                Surface {
                    Placeholder()
                }
            }
        }
    }
}

@Composable
private fun Placeholder() {
    Text(text = "AvatarPin", style = MaterialTheme.typography.headlineMedium)
}
