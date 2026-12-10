package com.fersaiyan.cyanbridge.heycyan

import java.util.UUID

internal object HeyCyanAdvertisement {
    val service: UUID = UUID.fromString("de5bf728-d711-4e47-af26-65e3012a5dc7")
    val notify: UUID = UUID.fromString("de5bf729-d711-4e47-af26-65e3012a5dc7")
    val write: UUID = UUID.fromString("de5bf72a-d711-4e47-af26-65e3012a5dc7")
    private val modelName = Regex("""^(?:M02S?|A02S)_|^CY \d{2}_|^L\s*801(?:_[0-9A-F]{4})?$""", RegexOption.IGNORE_CASE)

    /** Name matches are discovery hints. Only GATT validation allows the SDK to start. */
    fun matches(name: String?, services: List<UUID>): Boolean =
        service in services || (name != null && modelName.containsMatchIn(name.trim()))

    data class Characteristic(val properties: Int, val hasSubscriptionDescriptor: Boolean = false)

    fun gattProblem(characteristics: Map<UUID, Characteristic>?): String? {
        if (characteristics == null) return "Serviço HeyCyan de5bf728 ausente."
        val inbound = characteristics[notify]
        // Bluetooth GATT property bits: Notify (0x10) and Write Without Response (0x04).
        if (inbound == null || inbound.properties and 0x10 == 0 || !inbound.hasSubscriptionDescriptor) {
            return "Característica de notificações de5bf729 ausente ou sem Notify/CCCD."
        }
        val outbound = characteristics[write]
        if (outbound == null || outbound.properties and 0x04 == 0) {
            return "Característica de escrita de5bf72a ausente ou sem Write Without Response."
        }
        return null
    }
}
