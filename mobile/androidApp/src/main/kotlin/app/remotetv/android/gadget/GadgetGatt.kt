package app.remotetv.android.gadget

import kotlinx.coroutines.flow.Flow
import java.util.UUID

/** A gadget seen while scanning for [GadgetBle.SERVICE]. */
data class FoundGadget(val address: String, val name: String, val rssi: Int)

/** Scans for gadgets in their setup window. The flow runs until cancelled; it fails with [BleUnavailable]. */
fun interface GadgetScanner {
    fun scan(): Flow<FoundGadget>
}

/** Bluetooth is off, missing, or not permitted; [message] is for the owner. */
class BleUnavailable(message: String) : Exception(message)

/**
 * A GATT failure. [status] is the ATT/GATT status code when the stack reported one
 * (e.g. 3 write not permitted, 5 insufficient authentication, 13 invalid length, 137 auth failed).
 */
class GattException(message: String, val status: Int? = null) : Exception(message)

sealed interface GattEvent {
    data class Notified(val uuid: UUID, val value: ByteArray) : GattEvent {
        override fun equals(other: Any?) = other is Notified && other.uuid == uuid && other.value.contentEquals(value)
        override fun hashCode() = 31 * uuid.hashCode() + value.contentHashCode()
    }
    data class Disconnected(val reason: String) : GattEvent
}

/**
 * One GATT connection to one gadget, as suspend calls. The Android implementation is
 * [AndroidGadgetGatt]; tests use a fake. Calls are serialized by the implementation.
 */
interface GadgetGatt {
    /** Connects, bonds if the gadget asks (system passkey prompt), raises the MTU and discovers services. */
    suspend fun connect()

    /** Characteristics found in [GadgetBle.SERVICE] after [connect]. */
    val characteristics: Set<UUID>

    suspend fun read(uuid: UUID): ByteArray

    /** Write with response; throws [GattException] if the gadget refuses. */
    suspend fun write(uuid: UUID, value: ByteArray)

    /** Turns on notifications (writes the CCCD). */
    suspend fun subscribe(uuid: UUID)

    /** Notifications and the disconnect, in order. Hot: subscribe before [connect]. */
    val events: Flow<GattEvent>

    fun close()
}
