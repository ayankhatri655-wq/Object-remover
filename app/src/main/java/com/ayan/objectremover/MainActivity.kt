package com.ayan.objectremover

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.ayan.objectremover.ui.ObjectRemoverScreen
import com.ayan.objectremover.ui.theme.ObjectRemoverTheme
import com.bgs.updater.AppUpdateManager
import com.bgs.updater.UpdateConfig

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        AppUpdateManager.checkOnFreshLaunch(
            this,
            this,
            UpdateConfig("ayankhatri655-wq", "Object-remover", "Object Remover")
        )
        setContent {
            ObjectRemoverTheme {
                ObjectRemoverScreen()
            }
        }
    }
}
