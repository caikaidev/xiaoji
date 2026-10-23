package com.fuji.xiaoji.service

/** 纯逻辑：权限、锁屏和同次开机去重共同决定是否展示。 */
internal object RecoveryPromptPolicy {
    fun shouldShow(needed: Boolean, overlayAllowed: Boolean, locked: Boolean,
                   alreadyVisible: Boolean, shownThisBoot: Boolean): Boolean =
        needed && overlayAllowed && !locked && !alreadyVisible && !shownThisBoot
}
