package com.fuji.foundation.update

/** 保持同版本覆盖能力，但不允许降级或更换签名。 */
internal object SilentInstallPolicy {
    fun canInstall(
        currentPackage: String,
        archivePackage: String,
        currentVersion: Long,
        archiveVersion: Long,
        currentSigners: Set<String>,
        archiveSigners: Set<String>,
    ): Boolean = currentPackage == archivePackage && archiveVersion >= currentVersion &&
        currentSigners.isNotEmpty() && currentSigners == archiveSigners

    fun isReplacement(
        previousInstalledAt: Long,
        currentInstalledAt: Long,
        expectedVersion: Long,
        currentVersion: Long,
    ): Boolean = previousInstalledAt > 0L && currentInstalledAt > previousInstalledAt &&
        expectedVersion >= 0L && currentVersion == expectedVersion
}
