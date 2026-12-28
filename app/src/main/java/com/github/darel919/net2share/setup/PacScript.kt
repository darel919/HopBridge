package com.github.darel919.net2share.setup

internal object PacScript {
    fun render(snapshot: SetupSessionSnapshot): ByteArray {
        check(snapshot.pacEnabled)
        val script = """
            function FindProxyForURL(url, host) {
              var schemeEnd = url.indexOf("://");
              if (schemeEnd > 0) {
                var scheme = url.substring(0, schemeEnd).toLowerCase();
                var authorityStart = schemeEnd + 3;
                var authorityEnd = url.length;
                var slash = url.indexOf("/", authorityStart);
                var query = url.indexOf("?", authorityStart);
                var fragment = url.indexOf("#", authorityStart);
                if (slash >= 0 && slash < authorityEnd) authorityEnd = slash;
                if (query >= 0 && query < authorityEnd) authorityEnd = query;
                if (fragment >= 0 && fragment < authorityEnd) authorityEnd = fragment;
                var authority = url.substring(authorityStart, authorityEnd).toLowerCase();
                if (scheme === "http" && authority === "${snapshot.setupEndpoint.authority}") return "DIRECT";
              }
              return "PROXY ${snapshot.proxyEndpoint.authority}";
            }
        """.trimIndent() + "\n"
        check(script.all { it.code < 128 })
        val bytes = script.toByteArray(Charsets.US_ASCII)
        check(bytes.size < MAX_BYTES)
        return bytes
    }

    private const val MAX_BYTES = 4 * 1024
}
