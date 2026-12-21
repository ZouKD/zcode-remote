package dev.zcode.remote.terminal

internal fun canonicalWorkspaceKey(target: WorkspaceTarget): String =
    target.workspaceIdentity?.trim()?.takeIf { it.isNotEmpty() } ?: target.workspacePath

internal fun isBridgeableWorkspace(target: WorkspaceTarget): Boolean {
    if (target.kind != "remote") {
        return true
    }
    return !target.workspaceIdentity.isNullOrBlank() &&
        !target.remoteSessionId.isNullOrBlank()
}
