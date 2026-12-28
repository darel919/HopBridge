# Client setup

net2share provides protected local Wi-Fi and an explicit HTTP proxy. Joining Wi-Fi or opening the local page does not configure proxy use. The tablet approves one client before it can open a connection.

Before changing settings, record the current proxy choice and values. Keep the device on the protected Wi-Fi while using the local address. Do not use this proxy for confidential traffic on an untrusted network.

## Recommended setup with PAC

Start with automatic proxy configuration on clients that support it. Copy the PAC URL from the local setup page and paste it into the client’s automatic proxy configuration or setup-script field. A PAC file chooses a proxy for a request; it does not include the proxy password and does not configure every application.

For a missing or invalid credential, the proxy responds with HTTP 407 and `Proxy-Authenticate: Basic realm="net2share"`. When asked, use username `net2share` and the session password shown on the tablet. Some clients do not answer a Basic challenge while using PAC. If the PAC mode does not show an authentication prompt, try the client’s manual proxy mode. Manual mode still requires Basic challenge support. If the client cannot answer that challenge, it cannot use this proxy. PAC and challenge support have not been verified on the listed client families.

1. Join the SSID shown on the tablet. Stay connected if the client reports no internet.
2. Scan the setup QR or open the numeric local setup address shown on the tablet.
3. Select the closest device guide. Platform detection is a hint and can misidentify iPad desktop mode or other ambiguous browsers.
4. Save the PAC URL where available, then open a fresh HTTPS page. The tablet may ask its owner to approve the first eligible proxy request.
5. If the client has no PAC field or makes no proxy request, use the manual values below. A PAC download does not mean the client saved or used the script.

## Manual fallback

Manual mode is available when PAC is missing, blocked, ignored, or does not handle the authentication challenge. It does not remove the authentication requirement.

1. Choose Manual HTTP proxy in the client’s Wi-Fi, network, or system proxy settings.
2. Enter the host and port shown on the tablet.
3. When challenged, enter `net2share` and the session password shown on the tablet.
4. Open a fresh HTTPS page and ask the tablet owner to approve the client if prompted.

## Platform notes

Labels vary by OS version. Verify the exact path on the client before claiming compatibility.

### Android phones and tablets

Open the Wi-Fi network details and look for Edit or Advanced → Proxy. Choose Auto-config or PAC when available. Otherwise use Manual. Some Android versions or applications may not expose or use system PAC settings.

### iPhone and iPad

Open Wi-Fi → the network’s information button → Configure Proxy → Automatic when available. If the device uses desktop browsing mode, verify that the local guide’s platform selection is correct.

### Windows

Open Settings → Network & internet → Proxy. Use setup script for PAC when allowed. This is different from Automatically detect settings. The Windows proxy setting can affect multiple applications and networks; record the current values first.

### macOS

Open System Settings → Network → the active service → Details → Proxies. Check Automatic proxy configuration when available. Confirm the setting’s scope before saving.

### Linux and ChromeOS

Check the active network or desktop proxy controls for a PAC field. Managed ChromeOS devices may prevent changes. If no usable PAC setting exists, try manual proxy controls if they support Basic authentication.

### TVs, consoles, and other devices

Use manual settings only when the device exposes an HTTP proxy and can answer the Basic challenge. Wi-Fi association alone is not enough. Mark devices without those controls unsupported.

## Check and recover

Open a fresh HTTPS page after saving. The tablet distinguishes a setup-page request, a PAC response, a pending approval, and actual proxy traffic. Those events do not prove each other. If the tablet shows no proxy request, offer manual setup. A PAC fetch may be cached, blocked, or ignored; the host cannot tell which without more evidence.

The local page does not show a verified-browser badge unless a controlled HTTPS test origin is configured and a correlated request succeeds. No such origin is currently configured. Client authentication support, browser behavior, and physical compatibility remain unverified.

Restore previous settings before leaving the hotspot. Follow the [client rollback guide](client-rollback.md), including for a changed setup address. The proxy cannot make a stale private address safe on another network.

## Proxy limits

The proxy accepts authenticated HTTP/1.1 CONNECT requests to public HTTPS destinations on port 443 and relays encrypted TLS bytes without inspecting them. It does not carry UDP, QUIC, SOCKS, raw IP, or traffic from applications that ignore proxy configuration. The tablet reports upstream and external-source observations separately; a VPN transport does not prove which exit was selected.
