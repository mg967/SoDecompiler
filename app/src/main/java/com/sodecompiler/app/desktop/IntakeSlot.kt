package com.sodecompiler.app.desktop

/**
 * 窗口的「就地接文件」插槽。
 *
 * 跨窗口拖拽时，需要让被拖到的那个窗口自己把文件打开，而不是再开一个新窗口
 * （以前拖 .so 到 SO 窗口会多出一个一模一样的窗口，看着像复制了一份）。
 *
 * 面板在构造时把自己的 load 填进 slot.open，窗口创建成功后由服务登记到 id 上；
 * 返回 false 表示「这个文件我不接」，交由服务去驳回。
 */
class IntakeSlot {
    var open: ((String) -> Boolean)? = null
}
