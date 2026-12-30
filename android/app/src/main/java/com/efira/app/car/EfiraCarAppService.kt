package com.efira.app.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.SessionInfo
import androidx.car.app.validation.HostValidator
import com.efira.app.modem.ModemService

/**
 * Android Auto entry point (added for Uwai, not upstream): shows the serving cell on the car display
 * while Efira reads the modem. Sideloaded builds need Android Auto developer settings
 * ("Unknown sources") to appear in the car.
 */
class EfiraCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(sessionInfo: SessionInfo): Session {
        // Keep the modem reading while the car screen is up, same as opening the modem page.
        runCatching { ModemService.start(this) }
        return object : Session() {
            override fun onCreateScreen(intent: Intent): Screen = ServingCellScreen(carContext)
        }
    }
}
