package io.meshlink.transport

/**
 * Default no-op permission checker that grants all permissions.
 * Used in tests and on platforms where permissions are handled externally.
 */
internal class AlwaysGrantedPermissionChecker : PermissionChecker {
    override fun check(permission: PermissionChecker.Permission): PermissionChecker.PermissionStatus =
        PermissionChecker.PermissionStatus.GRANTED

    override fun checkAll(): List<PermissionChecker.PermissionResult> = emptyList()
}

/**
 * Permission checker that denies specific permissions (useful for testing).
 */
internal class ConfigurablePermissionChecker(
    private val statuses: Map<PermissionChecker.Permission, PermissionChecker.PermissionStatus> = emptyMap(),
    private val defaultStatus: PermissionChecker.PermissionStatus = PermissionChecker.PermissionStatus.GRANTED,
) : PermissionChecker {
    override fun check(permission: PermissionChecker.Permission): PermissionChecker.PermissionStatus =
        statuses[permission] ?: defaultStatus

    override fun checkAll(): List<PermissionChecker.PermissionResult> =
        PermissionChecker.Permission.entries.mapNotNull { perm ->
            val status = check(perm)
            if (status != PermissionChecker.PermissionStatus.GRANTED) {
                PermissionChecker.PermissionResult(perm, status)
            } else {
                null
            }
        }
}
