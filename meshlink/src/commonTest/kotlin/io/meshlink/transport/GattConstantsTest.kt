package io.meshlink.transport

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GattConstantsTest {

    @Test
    fun serviceUuidStartsWithMeshPrefix() {
        assertTrue(
            GattConstants.SERVICE_UUID.startsWith("4d455348"),
            "Service UUID should start with 'MESH' hex prefix (4d455348)"
        )
    }

    @Test
    fun advertisementUuidIs32BitBluetoothBase() {
        assertEquals(
            "4d455348-0000-1000-8000-00805f9b34fb",
            GattConstants.ADVERTISEMENT_UUID,
            "Advertisement UUID should be 32-bit 'MESH' in Bluetooth Base UUID"
        )
    }

    @Test
    fun fourCharacteristicsDefined() {
        val uuids = listOf(
            GattConstants.CONTROL_WRITE_UUID,
            GattConstants.CONTROL_NOTIFY_UUID,
            GattConstants.DATA_WRITE_UUID,
            GattConstants.DATA_NOTIFY_UUID,
        )
        assertEquals(4, uuids.size, "Should have exactly 4 characteristic UUIDs")
        assertEquals(4, uuids.toSet().size, "All 4 UUIDs should be unique")
    }

    @Test
    fun allUuidsAreLowercaseAndValid() {
        val uuidRegex = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        listOf(
            GattConstants.SERVICE_UUID,
            GattConstants.ADVERTISEMENT_UUID,
            GattConstants.CONTROL_WRITE_UUID,
            GattConstants.CONTROL_NOTIFY_UUID,
            GattConstants.DATA_WRITE_UUID,
            GattConstants.DATA_NOTIFY_UUID,
        ).forEach { uuid ->
            assertTrue(uuidRegex.matches(uuid), "UUID should be valid lowercase format: $uuid")
        }
    }

    @Test
    fun allUuidsShareMeshPrefix() {
        listOf(
            GattConstants.SERVICE_UUID,
            GattConstants.ADVERTISEMENT_UUID,
            GattConstants.CONTROL_WRITE_UUID,
            GattConstants.CONTROL_NOTIFY_UUID,
            GattConstants.DATA_WRITE_UUID,
            GattConstants.DATA_NOTIFY_UUID,
        ).forEach { uuid ->
            assertTrue(
                uuid.startsWith("4d455348"),
                "UUID should start with 'MESH' hex prefix: $uuid"
            )
        }
    }

    @Test
    fun characteristicUuidsShareServiceSuffix() {
        // All characteristic UUIDs share the same suffix after the offset field
        val serviceSuffix = GattConstants.SERVICE_UUID.substring(13) // "-1000-8000-000000000000"
        listOf(
            GattConstants.CONTROL_WRITE_UUID,
            GattConstants.CONTROL_NOTIFY_UUID,
            GattConstants.DATA_WRITE_UUID,
            GattConstants.DATA_NOTIFY_UUID,
        ).forEach { uuid ->
            assertTrue(
                uuid.substring(13) == serviceSuffix,
                "Characteristic UUID should share service suffix: $uuid"
            )
        }
    }

    // ── Payload UUID round-trip ────────────────────────────────────

    @Test
    fun payloadToUuidAndBack() {
        val payload = ByteArray(16) { (it * 17).toByte() }
        val uuid = GattConstants.payloadToUuid(payload)
        val decoded = GattConstants.uuidToPayload(uuid)
        assertTrue(
            payload.contentEquals(decoded),
            "payloadToUuid/uuidToPayload round-trip must preserve bytes"
        )
    }

    @Test
    fun writeCharacteristicsAreDistinctFromNotifyCharacteristics() {
        // Write characteristics (control + data) must be different from notify
        // characteristics so GATT servers can distinguish the direction.
        val writeUuids = setOf(GattConstants.CONTROL_WRITE_UUID, GattConstants.DATA_WRITE_UUID)
        val notifyUuids = setOf(GattConstants.CONTROL_NOTIFY_UUID, GattConstants.DATA_NOTIFY_UUID)
        assertTrue(
            writeUuids.intersect(notifyUuids).isEmpty(),
            "Write and notify UUIDs must not overlap"
        )
    }
}
