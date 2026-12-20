package com.wheat.hermesauto.car

import android.content.Intent
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/** One car connection: owns the sessions screen and the runtime lifecycle. */
class HermesCarSession(private val runtime: CarRuntime) : Session() {

    override fun onCreateScreen(intent: Intent): Screen {
        val screen = SessionsScreen(carContext, runtime)
        runtime.start(onStateChange = {
            carContext.mainExecutor.execute { screen.invalidate() }
        })
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                runtime.stop()
            }
        })
        return screen
    }
}
