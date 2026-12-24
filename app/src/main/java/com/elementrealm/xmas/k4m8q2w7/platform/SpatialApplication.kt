package com.elementrealm.xmas.k4m8q2w7.platform

import android.app.Application
import com.pico.spatial.ui.foundation.dsl.launch
import com.elementrealm.xmas.k4m8q2w7.mainApp

class SpatialApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        launch(::mainApp)
    }
}
