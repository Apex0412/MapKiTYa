package com.municipal.routing

import android.app.Application
import com.yandex.mapkit.MapKitFactory

class MunicipalRoutingApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.MAPKIT_KEY.isNotBlank()) {
            MapKitFactory.setApiKey(BuildConfig.MAPKIT_KEY)
        }
    }
}
