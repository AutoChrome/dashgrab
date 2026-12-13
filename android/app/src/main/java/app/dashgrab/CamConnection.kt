package app.dashgrab

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The dash cam's Wi-Fi has no internet, so Android would normally keep
 * sending traffic over mobile data (which is why the official app tells you
 * to turn mobile data off). Instead we ask for the Wi-Fi network directly and
 * pin this app to it. Nothing in this app needs the internet, and the rest of
 * the phone keeps using mobile data as normal.
 */
object CamConnection {
    enum class Status { NO_WIFI, CHECKING, CONNECTED, NOT_CAMERA }

    private val _status = MutableStateFlow(Status.NO_WIFI)
    val status: StateFlow<Status> = _status

    @Volatile
    var network: Network? = null
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.requestNetwork(request, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                network = n
                cm.bindProcessToNetwork(n)
                check()
            }

            override fun onLost(n: Network) {
                if (network == n) {
                    network = null
                    cm.bindProcessToNetwork(null)
                    _status.value = Status.NO_WIFI
                }
            }
        })
    }

    /** Re-test whether the current Wi-Fi is actually the dash cam. */
    fun check() {
        if (network == null) {
            _status.value = Status.NO_WIFI
            return
        }
        _status.value = Status.CHECKING
        scope.launch {
            _status.value = if (CamApi.ping()) Status.CONNECTED else Status.NOT_CAMERA
        }
    }
}
