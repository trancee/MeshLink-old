package io.meshlink.transport

/**
 * Checks BLE-related permissions required for mesh networking.
 * Platform implementations (Android/iOS) provide actual permission checks.
 */
internal interface PermissionChecker {

    enum class Permission {
        BLUETOOTH_SCAN,
        BLUETOOTH_CONNECT,
        BLUETOOTH_ADVERTISE,
        LOCATION,
    }

    enum class PermissionStatus {
        GRANTED,
        DENIED,
        NOT_DETERMINED,
        RESTRICTED,
    }

    data class PermissionResult(
        val permission: Permission,
        val status: PermissionStatus,
    )

    /**
     * Check the status of a specific permission.
     */
    fun check(permission: Permission): PermissionStatus

    /**
     * Check all required BLE permissions.
     * Returns list of permissions that are NOT granted.
     */
    fun checkAll(): List<PermissionResult>

    /**
     * Whether all required permissions are granted.
     */
    fun allGranted(): Boolean = checkAll().isEmpty()
}
