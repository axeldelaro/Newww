package com.zaagforge.studio

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.zaagforge.studio.ui.ZaagForgeApp
import com.zaagforge.studio.ui.ZaagForgeViewModel
import com.zaagforge.studio.ui.theme.ZaagForgeTheme

class MainActivity : ComponentActivity() {
    private val viewModel: ZaagForgeViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)
        setContent {
            ZaagForgeTheme {
                ZaagForgeApp(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        viewModel.pauseAudio()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val type = intent.type.orEmpty().lowercase()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                if (type.startsWith("text/plain")) {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                    if (!sharedText.isNullOrBlank()) {
                        viewModel.handleIncomingShareLink(sharedText)
                    }
                } else if (type.startsWith("audio/")) {
                    val streamUri = extractStreamUri(intent)
                    if (streamUri != null) {
                        viewModel.importSafAudio(streamUri)
                    }
                }
            }
            Intent.ACTION_VIEW -> {
                val dataUri = intent.data
                if (dataUri != null && (type.startsWith("audio/") || type.isEmpty())) {
                    viewModel.importSafAudio(dataUri)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractStreamUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
}
