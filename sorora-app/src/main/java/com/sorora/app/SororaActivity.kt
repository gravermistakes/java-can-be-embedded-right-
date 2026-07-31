package com.sorora.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.sorora.app.ui.SororaApp
import com.sorora.app.ui.SororaTheme

class SororaActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SororaTheme {
                SororaApp()
            }
        }
    }
}
