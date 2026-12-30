# Client setup

net2share provides protected local Wi-Fi and an explicit HTTP proxy. Joining Wi-Fi or opening the local page does not configure proxy use. Proxy authentication is off; clients do not need a separate proxy username or password.

Guest approval is off by default. Any device on the protected guest Wi-Fi can use the proxy within the session limits and destination rules. The owner can turn on **Require guest approval** in Settings before starting a session. When enabled, the first eligible guest request waits for the owner, and only one guest network address can be approved at a time. Approval is tied to the address seen on the guest network; net2share does not verify a device name or MAC address. Changing the setting applies to the next session.

Before changing client settings, record the current proxy choice and values. Keep the device on the protected Wi-Fi while using the local address.

## Recommended setup with PAC

Copy the PAC URL from the local setup page into the client’s automatic proxy configuration or setup-script field. A PAC file chooses the proxy for a request and does not configure every application. Proxy authentication stays off in either setup mode.

1. Join the SSID shown on the tablet. Stay connected if the client reports no internet. Wi-Fi Direct fallback appears as ordinary protected Wi-Fi; scan the Wi-Fi QR code. Guests do not need to install an app.
2. Scan the setup QR or open the numeric local setup address shown on the tablet.
3. Select the closest device guide. Platform detection is a hint and can misidentify iPad desktop mode or other ambiguous browsers.
4. Save the PAC URL where available, then open a fresh HTTPS page. If the owner has enabled guest approval, wait for the owner to allow the request, then retry.
5. If the client has no PAC field or makes no proxy request, use the manual values below. A PAC download does not mean the client saved or used the script.

## Manual fallback and saved credentials

Manual proxy setup uses the same access rules as PAC. Leave authentication off. If the client has a previously saved proxy username or password, clear those fields; net2share ignores any stale `Proxy-Authorization` header and never sends a 407 challenge.

1. Choose Manual HTTP proxy in the client’s Wi-Fi, network, or system proxy settings.
2. Enter the host and port shown on the tablet.
3. Turn proxy authentication off and remove any saved username or password.
4. Open a fresh HTTPS page. If guest approval is enabled for this session, ask the tablet owner to allow the request and retry.

## Platform notes

Labels vary by OS version. Verify the exact path on the client before claiming compatibility.

### Android phones and tablets

Open the Wi-Fi network details and look for Edit or Advanced → Proxy. Choose Auto-config or PAC when available. Otherwise choose Manual, enter the host and port, and leave authentication off. Some Android versions or applications may not expose or use system PAC settings.

### iPhone and iPad

Open Wi-Fi → the network’s information button → Configure Proxy. Try Automatic with the PAC URL. If it prompts for proxy credentials or does not send a request, choose Manual, enter the proxy host and port, turn Authentication off, and clear any saved username or password. If guest approval is enabled, wait for the owner to allow the request, then retry. Automatic proxy behavior has not been verified on iPhone.

### Windows

Open Settings → Network & internet → Proxy. Use setup script for PAC when allowed. This is different from Automatically detect settings. For Manual proxy setup, enter the host and port without authentication. The Windows proxy setting can affect multiple applications and networks; record the current values first.

### macOS

Open System Settings → Network → the active service → Details → Proxies. Check Automatic proxy configuration when available. For manual HTTP proxy, enter the host and port, leave authentication off, and clear saved proxy credentials. Confirm the setting’s scope before saving.

### Linux and ChromeOS

Check the active network or desktop proxy controls for a PAC field. Managed ChromeOS devices may prevent changes. If no usable PAC setting exists, try manual proxy controls with authentication off.

### TVs, consoles, and other devices

Use manual settings only when the device exposes an HTTP proxy and lets you leave authentication off. Wi-Fi association alone is not enough. Mark devices without those controls unsupported.

## Check and recover

Open a fresh HTTPS page after saving. The tablet distinguishes a setup-page request, a PAC response, a pending approval, and actual proxy traffic. Those events do not prove each other. If the tablet shows no proxy request, offer manual setup. A PAC fetch may be cached, blocked, or ignored; the host cannot tell which without more evidence.

If an old credential prompt remains after setup, return to the client’s proxy settings, turn authentication off, clear any saved proxy username or password, and reapply the host and port. The proxy does not issue a credential challenge. Restore previous proxy settings before leaving the hotspot. Follow the [client rollback guide](client-rollback.md), including for a changed setup address.

The local page does not show a verified-browser badge unless a controlled HTTPS test origin is configured and a correlated request succeeds. No such origin is currently configured. Client proxy behavior and physical compatibility remain unverified.

## Proxy limits

The proxy accepts well-formed HTTP/1.1 CONNECT requests to public HTTPS destinations on port 443 and relays encrypted TLS bytes without inspecting them. Requests are accepted only on the verified guest interface and its subnet. The proxy does not create a direct internet route; it uses the selected Android `Network` and rejects private or otherwise disallowed destinations. If **Require guest approval** is on, an outbound connection opens only after the owner allows the pending guest address.

Plain HTTP forwarding is off by default. The owner can turn on **Public HTTP (unencrypted)** in the active setup panel; it accepts only absolute-form GET and HEAD requests to public destinations on port 80, without request bodies or upgrades. Only a small allowlist of ordinary request headers is forwarded. Proxy authorization, origin authorization, cookies, and other unapproved headers are removed. Proxy credentials are not used, stored, or logged. HTTP requests and responses travel without TLS and can be read or changed in transit. Do not use this option for confidential content. Each HTTP request uses one connection, so when guest approval is enabled the owner may be asked to approve the same guest address again after a request finishes. HTTPS CONNECT on port 443 remains available with the option off.

The proxy does not carry UDP, QUIC, SOCKS, raw IP, or traffic from applications that ignore proxy configuration. The tablet reports upstream and external-source observations separately; a VPN transport does not prove which exit was selected.

## Reconnect

On Android versions that support custom hotspot credentials, the host can opt in to remembering the Wi-Fi name and password on that device. net2share saves the actual Android reservation only after a custom hotspot starts successfully. The values are encrypted with Android Keystore and kept in app-private, no-backup storage. Turning the option off removes the saved credential. Wi-Fi Direct fallback uses its own app-generated name and password, stable for that installation and stored encrypted in app-private, no-backup storage. If Android Keystore or storage is unavailable, startup is canceled and no temporary group is created. A saved Wi-Fi network does not start sharing by itself.

For proxy reconnect, join the protected Wi-Fi network and use the active session’s current PAC URL shown by the host. A previous session’s PAC URL may be stale even when the Wi-Fi name and password stayed the same. If the local proxy address or port changes, refresh the PAC URL or manual proxy host and port shown for the current session. Guest approval follows the setting selected before the current session started.
