package dev.zcode.remote.terminal

import org.json.JSONObject

data class WorkspaceTarget(
    val workspacePath: String,
    val workspaceIdentity: String?,
    val remoteSessionId: String?,
    val label: String,
    val kind: String,
    val connectionState: String?,
)

data class WorkspaceListResult(
    val workspaces: List<WorkspaceTarget>,
    val activeWorkspaceKey: String?,
    val activeTaskId: String?,
)

data class BootstrapResult(
    val windowControlSessionId: String,
    val desktopAppVersion: String?,
    val workspaces: List<WorkspaceTarget>,
    val mobileViewState: MobileViewState?,
    val mobileTaskViewEpoch: String?,
)

data class MobileViewState(
    val activeWorkspaceKey: String?,
    val activeTaskId: String?,
    val updatedAt: Long,
)

data class BridgeReady(
    val requestId: String,
    val bridgeSessionId: String,
    val bridgeGeneration: Int?,
    val recoveryId: String?,
    val bridgeToken: String,
    val workspaceKey: String,
    val workspacePath: String,
    val workspaceIdentity: String?,
)

data class BridgeOpenCommand(
    val requestId: String,
    val terminalClientSessionId: String,
    val bridgeSessionId: String,
    val workspaceKey: String,
    val bridgeGeneration: Int? = null,
    val recoveryId: String? = null,
    val taskId: String? = null,
    val taskHostId: String? = null,
    val fileTreeTaskId: String? = null,
)

sealed interface InboundAppPayload {
    data class Bootstrap(val result: BootstrapResult) : InboundAppPayload

    data class WorkspaceList(val result: WorkspaceListResult) : InboundAppPayload

    // 嵌套类与顶层模型同名，显式限定避免自引用
    data class BridgeReady(
        val ready: dev.zcode.remote.terminal.BridgeReady,
    ) : InboundAppPayload

    data class BridgeError(
        val requestId: String?,
        val reason: String,
        val error: String,
        val bridgeSessionId: String? = null,
        val bridgeGeneration: Int? = null,
        val recoveryId: String? = null,
    ) : InboundAppPayload

    data class BridgeDegraded(
        val bridgeSessionId: String?,
        val reason: String,
    ) : InboundAppPayload

    data class RpcFrame(val payload: JSONObject) : InboundAppPayload

    data class Raw(val payload: JSONObject) : InboundAppPayload
}
