package app.dashgrab

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.maplibre.android.MapLibre
import org.maplibre.android.module.http.HttpRequestUtil
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * The app is pinned to the dash cam's Wi-Fi, which has no internet. Map tiles
 * and update checks are sent over whichever network does have internet (home
 * Wi-Fi or mobile data) instead.
 */
object Net {
    private lateinit var app: Context

    /** False if the map engine couldn't start; the rest of the app still works. */
    var mapsReady = false
        private set

    fun init(context: Context) {
        app = context.applicationContext
        mapsReady = runCatching {
            MapLibre.getInstance(app)
            HttpRequestUtil.setOkHttpClient(internetClient)
        }.isSuccess
    }

    /** A network with working internet, if there is one. */
    @Suppress("DEPRECATION")
    fun internet(): Network? {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.let {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } == true
        }
    }

    /** Opens sockets on the internet network, chosen afresh for each connection. */
    private object InternetSockets : SocketFactory() {
        private fun f(): SocketFactory = internet()?.socketFactory ?: getDefault()
        override fun createSocket(): Socket = f().createSocket()
        override fun createSocket(host: String, port: Int): Socket = f().createSocket(host, port)
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            f().createSocket(host, port, localHost, localPort)
        override fun createSocket(host: InetAddress, port: Int): Socket = f().createSocket(host, port)
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            f().createSocket(address, port, localAddress, localPort)
    }

    val internetClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .socketFactory(InternetSockets)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    internet()?.getAllByName(hostname)?.toList() ?: Dns.SYSTEM.lookup(hostname)
            })
            .build()
    }
}
