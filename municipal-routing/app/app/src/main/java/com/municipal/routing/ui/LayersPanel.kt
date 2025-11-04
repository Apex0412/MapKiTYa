package com.municipal.routing.ui

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.municipal.routing.R

/**
 * Panel with layer toggles and opacity slider.
 */
class LayersPanel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : LinearLayout(context, attrs, defStyle) {

    enum class Layer { GEO, ROADS, GRID, ROUTES, BASE }

    interface Listener {
        fun onLayerToggled(layer: Layer, enabled: Boolean)
        fun onOpacityChanged(alpha: Float)
    }

    private val geoCheck: CheckBox
    private val roadsCheck: CheckBox
    private val gridCheck: CheckBox
    private val routesCheck: CheckBox
    private val baseCheck: CheckBox
    private val opacitySeek: SeekBar
    private val opacityLabel: TextView

    var listener: Listener? = null

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.view_layers_panel, this, true)
        geoCheck = findViewById(R.id.layerGeo)
        roadsCheck = findViewById(R.id.layerRoads)
        gridCheck = findViewById(R.id.layerGrid)
        routesCheck = findViewById(R.id.layerRoutes)
        baseCheck = findViewById(R.id.layerBase)
        opacitySeek = findViewById(R.id.opacitySeek)
        opacityLabel = findViewById(R.id.opacityValue)

        val checks = mapOf(
            geoCheck to Layer.GEO,
            roadsCheck to Layer.ROADS,
            gridCheck to Layer.GRID,
            routesCheck to Layer.ROUTES,
            baseCheck to Layer.BASE,
        )
        for ((view, layer) in checks) {
            view.setOnCheckedChangeListener { _, isChecked ->
                listener?.onLayerToggled(layer, isChecked)
            }
        }
        opacitySeek.progress = 80
        opacityLabel.text = "80%"
        opacitySeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                opacityLabel.text = "$progress%"
                listener?.onOpacityChanged(progress / 100f)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }
}
