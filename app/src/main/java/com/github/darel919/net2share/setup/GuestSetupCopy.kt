package com.github.darel919.net2share.setup

internal data class GuestGuideCopy(
    val setup: List<String>,
    val restore: String,
)

internal data class GuestSetupCopy(
    val title: String,
    val introduction: String,
    val deviceTitle: String,
    val deviceHint: String,
    val deviceLegend: String,
    val platformNames: Map<GuestPlatform, String>,
    val automaticTitle: String,
    val automaticDisabled: String,
    val proxyNotReady: String,
    val pacLabel: String,
    val selectHint: String,
    val pacReady: String,
    val authenticationTitle: String,
    val authenticationBody: String,
    val manualTitle: String,
    val hostLabel: String,
    val portLabel: String,
    val manualText: String,
    val saveWarning: String,
    val checkLink: String,
    val undoLink: String,
    val checkTitle: String,
    val checkText: String,
    val browserCheckNote: String,
    val undoTitle: String,
    val undoWarning: String,
    val restoreTitle: String,
    val guides: Map<GuestPlatform, GuestGuideCopy>,
    val helpTitle: String,
    val helpText: String,
    val footer: String,
    val sourceLabel: String,
) {
    companion object {
        fun forLanguage(language: GuestSetupLanguage): GuestSetupCopy = when (language) {
            GuestSetupLanguage.English -> english
            GuestSetupLanguage.Indonesian -> indonesian
        }

        private val english = GuestSetupCopy(
            title = "Choose your device",
            introduction = "Join the protected Wi-Fi shown on the tablet. If your device says the network has no internet, stay connected.",
            deviceTitle = "Set up this device",
            deviceHint = "The selected device is only a suggestion from this browser. iPad desktop mode and other ambiguous browsers may be misidentified.",
            deviceLegend = "Choose the closest match",
            platformNames = mapOf(
                GuestPlatform.Android to "Android",
                GuestPlatform.Apple to "iPhone or iPad",
                GuestPlatform.Windows to "Windows",
                GuestPlatform.MacOs to "macOS",
                GuestPlatform.ChromeOs to "ChromeOS",
                GuestPlatform.Other to "Other or unsure",
            ),
            automaticTitle = "Automatic setup",
            automaticDisabled = "Automatic setup is turned off for this session. Use the manual values below.",
            proxyNotReady = "The proxy is not ready yet. Keep this page open and ask the tablet owner to check the session status.",
            pacLabel = "Proxy auto-configuration URL",
            selectHint = "Tap this read-only field to select the whole address. Long-press to copy on touch screens, or use Ctrl+C / Command+C after selecting it.",
            pacReady = "Enter this URL in your device’s proxy auto-configuration setting, if available.",
            authenticationTitle = "For missing or invalid credentials, the proxy responds with HTTP 407 and Proxy-Authenticate: Basic realm=\"net2share\". Username:",
            authenticationBody = "The tablet owner has the eight-digit proxy PIN. PAC does not contain the PIN, and iPhone Automatic authentication has not been verified. If Automatic keeps asking for credentials, use Manual with Authentication enabled. A 407 means the PIN is missing or incorrect. For a 503, check the tablet for an approval request or an unavailable connection. A 403 can mean another device has the approval slot or the destination is blocked. A 429 asks you to wait 30 seconds before retrying.",
            manualTitle = "Manual settings",
            hostLabel = "Proxy address",
            portLabel = "Port",
            manualText = "Choose Manual HTTP proxy and enter the proxy address and port above. If the device shows an Authentication option, enable it. Use username net2share and enter the eight-digit proxy PIN shown on the tablet. The Wi-Fi password only joins this network; it is not the proxy PIN.",
            saveWarning = "Before saving, record your current proxy choice and values. Some settings affect other networks and can remain after you leave this Wi-Fi.",
            checkLink = "Check connection",
            undoLink = "Undo changes",
            checkTitle = "Check the connection",
            checkText = "After saving, open a fresh HTTPS page. The tablet may ask its owner to approve this device before traffic can pass. A Wi-Fi connection or PAC download alone does not prove that a browser used the proxy.",
            browserCheckNote = "No controlled HTTPS test origin is configured, so this page cannot show a verified browser result. Ask the tablet owner to check for an approval request or proxy activity.",
            undoTitle = "Undo changes before leaving",
            undoWarning = "Restore the proxy choice you recorded before you leave this network. Do not leave a private hotspot address configured for another network.",
            restoreTitle = "Restore these settings",
            guides = mapOf(
                GuestPlatform.Android to GuestGuideCopy(
                    listOf(
                        "Open this Wi-Fi network’s details and choose Edit or Advanced.",
                        "Choose Proxy, then Auto-config or PAC if your Android version offers it. Paste the URL above; otherwise choose Manual and enter the address and port below.",
                        "Save, then open a fresh HTTPS page. If the owner asks for approval, wait for approval and retry.",
                    ),
                    "Open this Wi-Fi network’s details and set Proxy to None, or restore the earlier choice. Check browser-specific proxy settings too.",
                ),
                GuestPlatform.Apple to GuestGuideCopy(
                    listOf(
                        "Open Wi-Fi settings and tap the information button for this network.",
                        "Choose Configure Proxy, then Automatic, and paste the URL above. If it keeps asking for proxy credentials, choose Manual, enter the address and port below, and enable Authentication.",
                        "For Manual, use username net2share and the tablet’s eight-digit proxy PIN, not the Wi-Fi password. If the tablet asks for approval, wait for the owner to approve the connection, then retry. iPhone Automatic authentication is not verified.",
                    ),
                    "Open this network’s Configure Proxy setting and select Off, or restore the earlier choice.",
                ),
                GuestPlatform.Windows to GuestGuideCopy(
                    listOf(
                        "Open Settings → Network & internet → Proxy and record the current values.",
                        "Use setup script and paste the URL above when allowed. This differs from Automatically detect settings. If setup scripts are unavailable, use Manual proxy setup with the address and port below.",
                        "Save and open a fresh HTTPS page. The Windows proxy choice can affect multiple apps and networks.",
                    ),
                    "Open Settings → Network & internet → Proxy and turn off Use setup script and Manual proxy setup, or restore the earlier values.",
                ),
                GuestPlatform.MacOs to GuestGuideCopy(
                    listOf(
                        "Open System Settings → Network and select the active network service.",
                        "Open Details → Proxies and choose Automatic proxy configuration. Paste the URL above. If unavailable, choose the HTTP proxy controls and enter the address and port below.",
                        "Save and open a fresh HTTPS page. Check whether the service setting also affects other networks.",
                    ),
                    "Open the active service’s Proxies settings and restore the choices you recorded before joining.",
                ),
                GuestPlatform.ChromeOs to GuestGuideCopy(
                    listOf(
                        "Open the connected network’s settings and check whether proxy settings are editable.",
                        "If a PAC or setup-script field is available, paste the URL above. Otherwise choose Manual and enter the address and port below.",
                        "Save and open a fresh HTTPS page. Managed devices may prevent proxy changes.",
                    ),
                    "Open the same network settings and restore the previous proxy choice. Ask the device administrator if the setting is managed.",
                ),
                GuestPlatform.Other to GuestGuideCopy(
                    listOf(
                        "Open the active network or desktop proxy settings and check which proxy fields are available.",
                        "If a PAC field exists, paste the URL above. Otherwise choose Manual HTTP proxy and enter the address and port below.",
                        "Save and open a fresh HTTPS page. Different apps may use different proxy settings.",
                    ),
                    "Open the same network or desktop proxy settings and restore the choice and values you recorded before joining.",
                ),
            ),
            helpTitle = "Troubleshooting",
            helpText = "A PAC request can be cached, blocked or ignored. If the tablet shows no proxy request after setup, try manual settings. Do not disable device security or replace a managed configuration.",
            footer = "This page works offline and does not use scripts, cookies, remote fonts or tracking. The source link needs internet access.",
            sourceLabel = "net2share source code",
        )

        private val indonesian = GuestSetupCopy(
            title = "Pilih perangkat Anda",
            introduction = "Hubungkan ke Wi-Fi terlindungi yang ditampilkan di tablet. Jika perangkat menyatakan jaringan tidak memiliki internet, tetap terhubung.",
            deviceTitle = "Siapkan perangkat ini",
            deviceHint = "Perangkat yang dipilih hanya saran dari browser ini. Mode desktop iPad dan browser lain yang ambigu dapat dikenali secara keliru.",
            deviceLegend = "Pilih yang paling sesuai",
            platformNames = mapOf(
                GuestPlatform.Android to "Android",
                GuestPlatform.Apple to "iPhone atau iPad",
                GuestPlatform.Windows to "Windows",
                GuestPlatform.MacOs to "macOS",
                GuestPlatform.ChromeOs to "ChromeOS",
                GuestPlatform.Other to "Lainnya atau belum yakin",
            ),
            automaticTitle = "Pengaturan otomatis",
            automaticDisabled = "Pengaturan otomatis dimatikan untuk sesi ini. Gunakan nilai manual di bawah.",
            proxyNotReady = "Proxy belum siap. Biarkan halaman ini terbuka dan minta pemilik tablet memeriksa status sesi.",
            pacLabel = "URL konfigurasi proxy otomatis",
            selectHint = "Ketuk kolom hanya-baca ini untuk memilih seluruh alamat. Tekan lama untuk menyalin di layar sentuh, atau gunakan Ctrl+C / Command+C setelah memilih.",
            pacReady = "Masukkan URL ini pada pengaturan konfigurasi proxy otomatis perangkat jika tersedia.",
            authenticationTitle = "Untuk kredensial yang tidak ada atau tidak valid, proxy merespons dengan HTTP 407 dan Proxy-Authenticate: Basic realm=\"net2share\". Nama pengguna:",
            authenticationBody = "Pemilik tablet memiliki PIN proxy delapan digit. PAC tidak menyimpan PIN tersebut, dan autentikasi Otomatis iPhone belum diverifikasi. Jika Otomatis terus meminta kredensial, gunakan Manual dan aktifkan Autentikasi. HTTP 407 berarti PIN tidak ada atau salah. Jika muncul HTTP 503, periksa apakah tablet meminta persetujuan atau koneksi sedang tidak tersedia. HTTP 403 dapat berarti perangkat lain menempati slot persetujuan atau tujuan diblokir. HTTP 429 meminta Anda menunggu 30 detik sebelum mencoba lagi.",
            manualTitle = "Pengaturan manual",
            hostLabel = "Alamat proxy",
            portLabel = "Port",
            manualText = "Pilih proxy HTTP Manual dan isi alamat serta port proxy di atas. Jika perangkat menampilkan opsi Autentikasi, aktifkan opsi itu. Gunakan nama pengguna net2share, lalu isi PIN proxy delapan digit yang ditampilkan di tablet. Kata sandi Wi-Fi hanya untuk bergabung ke jaringan; itu bukan PIN proxy.",
            saveWarning = "Sebelum menyimpan, catat pilihan dan nilai proxy saat ini. Beberapa pengaturan berlaku untuk jaringan lain dan dapat tetap aktif setelah Anda meninggalkan Wi-Fi ini.",
            checkLink = "Periksa koneksi",
            undoLink = "Batalkan perubahan",
            checkTitle = "Periksa koneksi",
            checkText = "Setelah menyimpan, buka halaman HTTPS baru. Pemilik tablet mungkin perlu menyetujui perangkat ini sebelum trafik dapat lewat. Koneksi Wi-Fi atau unduhan PAC saja tidak membuktikan bahwa browser memakai proxy.",
            browserCheckNote = "Belum ada tujuan uji HTTPS terkontrol, jadi halaman ini tidak dapat menampilkan hasil browser terverifikasi. Minta pemilik tablet memeriksa permintaan persetujuan atau aktivitas proxy.",
            undoTitle = "Batalkan perubahan sebelum pergi",
            undoWarning = "Pulihkan pilihan proxy yang Anda catat sebelum meninggalkan jaringan ini. Jangan biarkan alamat hotspot privat dikonfigurasi untuk jaringan lain.",
            restoreTitle = "Pulihkan pengaturan ini",
            guides = mapOf(
                GuestPlatform.Android to GuestGuideCopy(
                    listOf(
                        "Buka detail jaringan Wi-Fi ini lalu pilih Edit atau Lanjutan.",
                        "Pilih Proxy, lalu Konfigurasi otomatis atau PAC jika tersedia pada versi Android Anda. Tempel URL di atas; jika tidak tersedia, pilih Manual dan isi alamat serta port di bawah.",
                        "Simpan, lalu buka halaman HTTPS baru. Jika pemilik meminta persetujuan, tunggu persetujuan lalu coba lagi.",
                    ),
                    "Buka detail jaringan Wi-Fi ini dan atur Proxy ke Tidak ada, atau pulihkan pilihan sebelumnya. Periksa juga pengaturan proxy khusus browser.",
                ),
                GuestPlatform.Apple to GuestGuideCopy(
                    listOf(
                        "Buka pengaturan Wi-Fi dan ketuk tombol informasi untuk jaringan ini.",
                        "Pilih Konfigurasi Proxy, lalu Otomatis dan tempel URL di atas. Jika terus meminta kredensial proxy, pilih Manual, isi alamat dan port di bawah, lalu aktifkan Autentikasi.",
                        "Untuk Manual, gunakan nama pengguna net2share dan PIN proxy delapan digit dari tablet, bukan kata sandi Wi-Fi. Jika tablet meminta persetujuan, tunggu hingga pemilik mengizinkan koneksi, lalu coba lagi. Autentikasi Otomatis iPhone belum diverifikasi.",
                    ),
                    "Buka pengaturan Konfigurasi Proxy jaringan ini dan pilih Mati, atau pulihkan pilihan sebelumnya.",
                ),
                GuestPlatform.Windows to GuestGuideCopy(
                    listOf(
                        "Buka Pengaturan → Jaringan & internet → Proxy dan catat nilai saat ini.",
                        "Gunakan Skrip penyiapan dan tempel URL di atas jika diizinkan. Ini berbeda dari Deteksi pengaturan secara otomatis. Jika skrip tidak tersedia, gunakan penyiapan proxy Manual dengan alamat dan port di bawah.",
                        "Simpan dan buka halaman HTTPS baru. Pilihan proxy Windows dapat memengaruhi banyak aplikasi dan jaringan.",
                    ),
                    "Buka Pengaturan → Jaringan & internet → Proxy, lalu matikan Gunakan skrip penyiapan dan Penyiapan proxy manual, atau pulihkan nilai sebelumnya.",
                ),
                GuestPlatform.MacOs to GuestGuideCopy(
                    listOf(
                        "Buka Pengaturan Sistem → Jaringan dan pilih layanan jaringan yang aktif.",
                        "Buka Detail → Proxy dan pilih konfigurasi proxy otomatis. Tempel URL di atas. Jika tidak tersedia, pilih kontrol proxy HTTP dan isi alamat serta port di bawah.",
                        "Simpan dan buka halaman HTTPS baru. Periksa apakah pengaturan layanan juga berlaku untuk jaringan lain.",
                    ),
                    "Buka pengaturan Proxy layanan aktif dan pulihkan pilihan yang dicatat sebelum bergabung.",
                ),
                GuestPlatform.ChromeOs to GuestGuideCopy(
                    listOf(
                        "Buka pengaturan jaringan yang terhubung dan periksa apakah pengaturan proxy dapat diedit.",
                        "Jika tersedia kolom PAC atau skrip penyiapan, tempel URL di atas. Jika tidak, pilih Manual dan isi alamat serta port di bawah.",
                        "Simpan dan buka halaman HTTPS baru. Perangkat yang dikelola dapat melarang perubahan proxy.",
                    ),
                    "Buka pengaturan jaringan yang sama dan pulihkan pilihan proxy sebelumnya. Hubungi administrator perangkat jika pengaturan dikelola.",
                ),
                GuestPlatform.Other to GuestGuideCopy(
                    listOf(
                        "Buka pengaturan proxy jaringan aktif atau desktop dan periksa kolom proxy yang tersedia.",
                        "Jika ada kolom PAC, tempel URL di atas. Jika tidak, pilih proxy HTTP Manual dan isi alamat serta port di bawah.",
                        "Simpan dan buka halaman HTTPS baru. Aplikasi berbeda dapat memakai pengaturan proxy yang berbeda.",
                    ),
                    "Buka pengaturan proxy jaringan atau desktop yang sama dan pulihkan pilihan serta nilai yang dicatat sebelum bergabung.",
                ),
            ),
            helpTitle = "Pemecahan masalah",
            helpText = "Permintaan PAC dapat di-cache, diblokir, atau diabaikan. Jika tablet tidak menunjukkan permintaan proxy setelah penyiapan, coba pengaturan manual. Jangan mematikan keamanan perangkat atau mengganti konfigurasi yang dikelola.",
            footer = "Halaman ini bekerja secara offline dan tidak memakai skrip, cookie, font jarak jauh, atau pelacakan. Tautan sumber memerlukan internet.",
            sourceLabel = "kode sumber net2share",
        )
    }
}
