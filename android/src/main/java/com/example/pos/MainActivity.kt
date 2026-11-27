package com.example.pos

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import kotlinx.coroutines.MainScope
import java.util.UUID

class PosApp : Application() {
    lateinit var register: Register

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("pos", MODE_PRIVATE)
        val terminalId = prefs.getString("terminal_id", null)
            ?: "terminal-${UUID.randomUUID().toString().take(4)}".also { prefs.edit().putString("terminal_id", it).apply() }
        register = Register(Api(terminalId), MainScope())
        register.refresh()
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val register = (application as PosApp).register
        setContent { MaterialTheme { RegisterScreen(register) } }
    }
}
