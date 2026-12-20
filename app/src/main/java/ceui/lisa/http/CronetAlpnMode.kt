package ceui.lisa.http

/** Protocol policy for the shared Pixiv direct-connect Cronet engine and its edge probes. */
enum class CronetAlpnMode(val id: String, val quicEnabled: Boolean, val http2Enabled: Boolean) {
    AUTO("auto", true, true),
    HTTP_1_1("http/1.1", false, false),
    H2("h2", false, true),
    H3("h3", true, false),
    ;

    fun accepts(protocol: String?): Boolean = when (this) {
        AUTO -> true
        HTTP_1_1, H2 -> id.equals(protocol, ignoreCase = true)
        H3 -> id.equals(protocol, ignoreCase = true) || protocol?.startsWith("h3-", ignoreCase = true) == true
    }

    fun mismatchMessage(protocol: String?): String =
        "Cronet ALPN requires $id, negotiated ${protocol?.takeIf { it.isNotBlank() } ?: "unknown"}"

    companion object {
        @JvmStatic
        fun fromId(id: String?): CronetAlpnMode = entries.firstOrNull { it.id == id } ?: AUTO
    }
}
