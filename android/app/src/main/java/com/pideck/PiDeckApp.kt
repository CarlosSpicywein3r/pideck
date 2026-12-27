package com.pideck

import android.app.Application
import com.pideck.core.AppContainer
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

open class PiDeckApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // Android 7 ships a cut-down "BC" provider; swap in the full one so modern SSH
        // algorithms (ed25519, curve25519) used by Raspberry Pi OS work.
        Security.removeProvider("BC")
        Security.addProvider(BouncyCastleProvider())
        container = AppContainer(this)
    }
}
