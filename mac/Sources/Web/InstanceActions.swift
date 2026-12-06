import SwiftUI

/// 实例页的动作集合：网页顶栏已移除，动作改由系统菜单栏的「实例」「页面」菜单触发
struct InstanceActions {
    var instanceID: UUID
    var addInstance: () -> Void
    var refresh: () -> Void
    var copyLink: () -> Void
    var openInSafari: () -> Void
    var remove: () -> Void
    var backToList: () -> Void
}

/// 当前实例页的动作：菜单栏命令从这里取。
/// 用静态入口而不是 SwiftUI 的 focusedSceneValue：窗口不聚焦时场景值取不到，菜单会整片变灰。
@MainActor
enum InstanceActionsStore {
    static var current: InstanceActions?
}
