package com.wheat.hermesauto.car

import android.content.pm.ApplicationInfo
import androidx.car.app.CarAppService
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator

/** Android Auto entry point: the host binds this to render the messaging UI. */
class HermesCarAppService : CarAppService() {

    override fun createHostValidator(): HostValidator =
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            // Personal sideloaded build: the phone is the only host that matters.
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        }

    override fun onCreateSession(): Session {
        val runtime = CarRuntimeHolder.ensure(applicationContext)
        return HermesCarSession(runtime)
    }
}
