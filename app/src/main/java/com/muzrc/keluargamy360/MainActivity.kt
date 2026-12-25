package com.muzrc.keluargamy360

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.muzrc.keluargamy360.ui.navigation.AppNavigation
import com.muzrc.keluargamy360.ui.theme.KeluargaMY360Theme
import com.muzrc.keluargamy360.util.ApkUpdateInstaller

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        runCatching { ApkUpdateInstaller.handleInstallIntent(this, intent) }
        setContent {
            KeluargaMY360Theme {
                AppNavigation()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        runCatching {
            ApkUpdateInstaller.syncPendingDownload(
                context = this,
                autoLaunchIfReady = true,
                isForegroundContext = true
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        runCatching { ApkUpdateInstaller.handleInstallIntent(this, intent) }
    }
}
