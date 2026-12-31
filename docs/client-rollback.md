# Client proxy rollback

Stopping HopBridge does **not** clear proxy settings saved on guest devices. Restore them before using another network.

| Platform | Steps |
|---|---|
| **iPhone / iPad** | Settings → Wi-Fi → **ⓘ** on the HopBridge network → **Configure Proxy** → **Off** |
| **Android** | Wi-Fi details → Edit / Advanced → **Proxy** → **None** |
| **Windows** | Settings → Network & internet → **Proxy** → turn off **Use setup script** and **Manual proxy setup** |
| **macOS** | System Settings → Network → active service → Details → **Proxies** → disable HopBridge PAC/HTTP entries |
| **Linux / ChromeOS** | Revert the network/desktop proxy settings you changed during setup |
| **Other devices** | Restore the proxy choice recorded before joining |

## Verify

1. Confirm the HopBridge host and port are no longer selected (also check any browser-specific proxy override).
2. Reconnect to your usual network.
3. Load a fresh HTTPS page to confirm normal connectivity.
