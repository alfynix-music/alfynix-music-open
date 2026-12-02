package `in`.alfynix.music

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*

class MusicActivity : ComponentActivity() {
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var connection: ListenableFuture<MediaController>
    private var player by mutableStateOf<MediaController?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars =
            SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.WHITE)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        Store.init(this)
        connection =
            MediaController.Builder(
                    this,
                    SessionToken(this, ComponentName(this, PlaybackService::class.java)),
                )
                .buildAsync()
        connection.addListener(
            {
                runCatching { player = connection.get() }
                    .onFailure { Store.notice = "Could not connect to playback." }
            },
            ContextCompat.getMainExecutor(this),
        )
        if (savedInstanceState == null) receive(intent)
        jobs.launch {
            runCatching { Store.sync() }
                .onFailure {
                    Store.notice = "Offline library · pull up your library again to sync."
                }
        }
        setContent {
            Box(Modifier.fillMaxSize()) {
                MusicApp(player) { startActivity(Intent(Intent.ACTION_VIEW, Store.loginUrl())) }
                var launching by remember { mutableStateOf(savedInstanceState == null) }
                LaunchedEffect(Unit) {
                    delay(650)
                    launching = false
                }
                androidx.compose.animation.AnimatedVisibility(
                    launching,
                    exit = androidx.compose.animation.fadeOut(),
                ) {
                    Column(
                        Modifier.fillMaxSize().background(Color(0xfffffbfc)),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Image(painterResource(R.drawable.icon), null, Modifier.size(80.dp))
                        Spacer(Modifier.height(14.dp))
                        Text("Alfynix Music", color = Color(0xff201f24), fontSize = 27.sp)
                        Text("S O U N D   S T U D I O", color = Color(0xffb72d50), fontSize = 10.sp)
                    }
                }
            }
        }
    }

    private fun receive(intent: Intent?) {
        val uri = intent?.data ?: return
        if (
            uri.scheme != BuildConfig.APPLICATION_ID + ".auth" ||
                uri.host != "login" ||
                uri.path != "/callback"
        )
            return
        val code = uri.getQueryParameter("code") ?: return
        jobs.launch {
            runCatching { Store.login(code) }
                .onFailure { Store.notice = it.message ?: "Sign-in failed." }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    override fun onDestroy() {
        MediaController.releaseFuture(connection)
        jobs.cancel()
        super.onDestroy()
    }
}
