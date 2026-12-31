package com.github.darel919.hopbridge.proxy.masque

internal data class MasqueServerConfiguration(
    val identity: MasqueTlsIdentity,
    val uriTemplate: String,
) {
    val authority: MasqueAuthority = requireNotNull(MasqueUriTemplate.parse(uriTemplate)) {
        "The MASQUE URI template is invalid."
    }.authority

    init {
        require(authority == identity.authority) {
            "The MASQUE URI authority must match the selected TLS identity."
        }
    }
}
