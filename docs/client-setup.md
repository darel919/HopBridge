# Client setup

Guests join the HopBridge Wi-Fi network, then configure an HTTP proxy. Joining Wi-Fi alone does **not** route traffic — the client may show "No internet" until the proxy is set.

- **Proxy authentication:** Always **Off**. Clear any previously saved username or password.
- **Guest approval:** Off by default. If enabled in Settings, the first request waits until you tap **Allow once** on the host.

## Automatic setup (PAC)

1. Join the Wi-Fi network shown on the host (scan the Wi-Fi QR, or tap **Show Wi-Fi name and password** below it).
2. Scan the setup QR code or open the local setup address shown on the host.
3. Copy the **Automatic proxy URL** (full URL, including `http://`, port, and path).
4. Paste it into the client's **Automatic / PAC** proxy setting and save.
5. Open a fresh HTTPS page to confirm connectivity.

## Manual fallback

Use manual mode if the client has no PAC field or doesn't send requests with Automatic proxy:

1. Open the client's Wi-Fi proxy settings and select **Manual**.
2. Enter the **host** and **port** shown on the host.
3. Leave **Authentication** off and clear saved credentials.
4. Save and open a fresh HTTPS page.

## Where to find proxy settings

| Platform | Path |
|---|---|
| **iPhone / iPad** | Settings → Wi-Fi → **ⓘ** → **Configure Proxy** → **Automatic** (paste PAC URL) or **Manual** |
| **Android** | Wi-Fi details → Edit / Advanced → **Proxy** → **Auto-config / PAC** or **Manual** |
| **Windows** | Settings → Network & internet → **Proxy** → **Use setup script** (PAC) or **Manual** |
| **macOS** | System Settings → Network → active service → Details → **Proxies** |
| **Linux / ChromeOS** | Active network or desktop proxy settings (managed devices may lock this) |
| **TVs / consoles** | Manual HTTP proxy only, if authentication can be left off |

## Reconnecting

- **Wi-Fi Direct** keeps the same encrypted network name and password per installation, so clients can save and rejoin without rescanning the Wi-Fi QR.
- Re-check the **PAC URL** or **manual host/port** if the host's setup address or port changes.

## Troubleshooting

- **No internet after joining:** Confirm the proxy is saved for that Wi-Fi network (don't leave the Automatic URL blank).
- **Credential prompt:** Turn proxy authentication off, clear any saved username/password, and re-save. HopBridge never sends a `407` challenge.
- **Some apps fail:** The proxy handles TCP `CONNECT` on common public ports (plus optional port `80` `GET`/`HEAD` if enabled). UDP, QUIC, and SOCKS only work through the optional SOCKS5 proxy toggle (for apps with their own SOCKS5 settings); apps that ignore both the Wi-Fi proxy and SOCKS5 settings still fail.
- **Leaving the network:** Follow the [client rollback guide](client-rollback.md) to restore normal proxy settings.
