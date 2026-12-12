package com.pideck.core

import android.content.Context
import com.pideck.modules.dashboard.AgentClient
import com.pideck.modules.terminal.SshSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** App-wide singletons. Lives in the Application, so connections survive screen rotation. */
class AppContainer(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val profiles = ProfileStore(context)
    val agent = AgentClient(scope)
    val ssh = SshSession(scope, profiles)
}
