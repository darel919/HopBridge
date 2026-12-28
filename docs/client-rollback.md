# Client proxy rollback

Stop sharing does not restore settings on another device. Before changing a client, record its proxy mode and existing values. Restore them before leaving the net2share Wi-Fi or using another network.

## Android phones and tablets

Open the net2share Wi-Fi network details and set Proxy to None, or restore the earlier choice and values. Check browser-specific proxy settings as well.

## iPhone and iPad

Open Wi-Fi, tap the information button for the net2share network, and set Configure Proxy to Off. Restore the earlier choice if the network already had a proxy.

## Windows

Open Settings → Network & internet → Proxy. Turn off Use setup script and Manual proxy setup, or restore the values recorded before joining. Check any browser-specific proxy setting separately. This system setting can affect multiple applications.

## macOS

Open System Settings → Network → the active service → Details → Proxies. Turn off the net2share PAC or HTTP proxy selection and restore the previous entries.

## Linux and ChromeOS

Open the same network or desktop proxy settings used during setup. Restore the recorded PAC, manual, or automatic-detection choice. If the setting is managed, ask the administrator to restore it.

## Other devices

Return to the client’s network or system proxy settings and restore the values recorded before joining. If the device has no way to restore a managed setting, do not replace it with net2share settings.

## Confirm restoration

1. Confirm the private net2share host and port are no longer selected.
2. Reconnect to the usual network if needed.
3. Open a new HTTPS page and confirm normal connectivity.
4. If the hotspot address changed during the session, remove the old address rather than reusing it on another network.

OS labels vary by version. Use the client’s own settings help when the path differs. Do not disable security settings or override a managed proxy policy.
