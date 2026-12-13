package app.dashgrab

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import app.dashgrab.ui.AppScreen
import app.dashgrab.ui.DashGrabTheme

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Needed to show download progress while the app is in the background.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        Updater.checkOnce(this)
        setContent {
            DashGrabTheme { AppScreen(vm) }
        }
    }

    override fun onResume() {
        super.onResume()
        // Coming back from Wi-Fi settings: see if we're on the camera now.
        CamConnection.check()
    }
}
