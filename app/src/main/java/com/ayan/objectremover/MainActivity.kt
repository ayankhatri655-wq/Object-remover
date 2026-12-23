package com.ayan.objectremover

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.ayan.objectremover.ui.ObjectRemoverScreen
import com.ayan.objectremover.ui.theme.ObjectRemoverTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ObjectRemoverTheme {
                ObjectRemoverScreen()
            }
        }
    }
}
