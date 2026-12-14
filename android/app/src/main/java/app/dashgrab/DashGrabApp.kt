package app.dashgrab

import android.app.Application

class DashGrabApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Downloads.init(this)
        GpsRepo.init(this)
        LibraryStore.init(this)
        Net.init(this)
        CamConnection.start(this)
    }
}
