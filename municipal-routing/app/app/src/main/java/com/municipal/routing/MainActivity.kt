package com.municipal.routing

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.commit
import com.municipal.routing.ui.MapFragment
import com.yandex.mapkit.MapKitFactory

/**
 * Main entry point. Hosts a single [MapFragment] responsible for UI logic.
 */
class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        MapKitFactory.setApiKey(BuildConfig.MAPKIT_KEY)
        if (savedInstanceState == null) {
            supportFragmentManager.commit {
                replace(R.id.container, MapFragment.newInstance())
            }
        }
    }
}
