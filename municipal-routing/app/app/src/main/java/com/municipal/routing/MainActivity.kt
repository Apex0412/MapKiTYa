package com.municipal.routing

import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.commit
import com.municipal.routing.ui.MapFragment

/**
 * Main entry point. Hosts a single [MapFragment] responsible for UI logic.
 */
class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.MAPKIT_KEY.isBlank()) {
            setContentView(TextView(this).apply {
                gravity = Gravity.CENTER
                setText(R.string.mapkit_key_required)
            })
            return
        }

        setContentView(R.layout.activity_main)
        if (savedInstanceState == null) {
            supportFragmentManager.commit {
                replace(R.id.container, MapFragment.newInstance())
            }
        }
    }
}
