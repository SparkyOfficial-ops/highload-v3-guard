package io.highloadguard.model

sealed interface Asset {
    val typeName: String
    val masterAddress: String?

    data object Ton : Asset {
        override val typeName: String = "TON"
        override val masterAddress: String? = null
    }

    data class Jetton(override val masterAddress: String) : Asset {
        init {
            require(masterAddress.isNotBlank()) { "jetton master address must not be blank" }
        }

        override val typeName: String = "JETTON"
    }

    companion object {
        fun fromRaw(type: String, master: String?): Asset = when (type.uppercase()) {
            "TON" -> Ton
            "JETTON" -> Jetton(requireNotNull(master) { "JETTON asset requires asset_master" })
            else -> error("Unknown asset type: $type")
        }
    }
}
