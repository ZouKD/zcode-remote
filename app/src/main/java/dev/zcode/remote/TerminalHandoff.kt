package dev.zcode.remote

import android.content.Context
import dev.zcode.remote.terminal.NativeTerminalService
import dev.zcode.remote.terminal.TerminalOwnershipCoordinator
import dev.zcode.remote.terminal.WebTerminalHost

internal object WebTerminalHostRegistry {
    @Volatile
    var host: WebTerminalHost? = null

    @Volatile
    var instanceId: String? = null

    @Volatile
    var instanceName: String? = null

    fun register(host: WebTerminalHost, instanceId: String, instanceName: String) {
        this.host = host
        this.instanceId = instanceId
        this.instanceName = instanceName
    }

    fun updateInstance(instanceId: String, instanceName: String) {
        this.instanceId = instanceId
        this.instanceName = instanceName
    }

    fun unregister(host: WebTerminalHost) {
        if (this.host === host) {
            this.host = null
            instanceId = null
            instanceName = null
        }
    }
}

/** 进程内唯一的前后台交接协调器，WebView 页面与原生后台观察通过它交接唯一 relay 连接。 */
internal object TerminalHandoff {
    @Volatile
    private var coordinatorInstance: TerminalOwnershipCoordinator? = null

    fun processCoordinator(context: Context): TerminalOwnershipCoordinator {
        coordinatorInstance?.let { return it }
        synchronized(this) {
            coordinatorInstance?.let { return it }
            val appContext = context.applicationContext
            val webHost = object : WebTerminalHost {
                private val current: WebTerminalHost?
                    get() = WebTerminalHostRegistry.host

                override fun isRemotePageValid(): Boolean =
                    current?.isRemotePageValid() == true

                override suspend fun isRemotePageReadyForHandoff(): Boolean =
                    current?.isRemotePageReadyForHandoff() == true

                override suspend fun pauseRemoteSockets(timeoutMs: Long): Boolean =
                    current?.pauseRemoteSockets(timeoutMs) ?: false

                override fun resumeRemoteSockets() {
                    current?.resumeRemoteSockets()
                }

                override fun reloadRemotePage(url: String?): Boolean =
                    current?.reloadRemotePage(url) == true
            }
            return TerminalOwnershipCoordinator(
                webHost = webHost,
                notificationPermissionGranted = { Notifier.canPost(appContext) },
                startNative = {
                    val instanceId = WebTerminalHostRegistry.instanceId
                    val instanceName = WebTerminalHostRegistry.instanceName ?: instanceId
                    if (instanceId.isNullOrBlank()) {
                        throw IllegalStateException("Active instance unavailable")
                    }
                    if (!NativeTerminalService.startObservation(
                            appContext,
                            instanceId,
                            instanceName.orEmpty(),
                        )
                    ) {
                        throw IllegalStateException("Native terminal observation start rejected")
                    }
                },
                stopNative = { NativeTerminalService.stopObservation(appContext) },
            ).also { coordinatorInstance = it }
        }
    }
}
