package com.fersaiyan.cyanbridge.heycyan

import java.util.UUID

internal object HeyCyanAdvertisement {
    private val service = UUID.fromString("de5bf728-d711-4e47-af26-65e3012a5dc7")
    private val modelName = Regex("""^(?:M02S?|A02S)_|^CY \d{2}_""")

    fun matches(name: String?, services: List<UUID>): Boolean =
        service in services || (name != null && modelName.containsMatchIn(name.trim()))
}
