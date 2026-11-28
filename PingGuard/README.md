# PingGuard

Pemantau latensi real-time dengan penstabil lonjakan untuk Android (Kotlin + Jetpack Compose, minSdk 29).

## Yang dilakukan aplikasi (nyata)
| Komponen | Fungsi |
|---|---|
| `LatencyPredictor` | EWMA + deviasi ala Jacobson/Karels + tren median -> skor risiko lonjakan 0..100 dan latensi "stabil" yang laju perubahannya dibatasi 10%/sampel |
| `SignalTracker` | RSSI dihaluskan, kemiringan dB/10 dtk, histeresis; pulih selalu lewat RECOVERING |
| `StabilityController` | STEADY -> WATCH -> PROTECT -> RECOVERING -> STEADY; naik cepat, turun lambat; interval probe dikembalikan linear |
| `WifiLowLatencyBoost` | Menahan WifiLock `FULL_LOW_LATENCY` selama tahap bukan STEADY (dilepas hanya setelah pemulihan selesai) |
| `NetworkAdvisor` / `AlertPolicy` | Saran + notifikasi (cooldown 90 dtk) yang membuka panel jaringan sistem sekali ketuk |
| `RateGovernor` | Pengatur laju trafik latar berbasis delay antrean (target 20 ms, 10 ms saat sinyal lemah): turun cepat (x0,85 / x0,65 saat parah atau PROTECT), naik perlahan (x1,04 + 20 kbps per 0,5 dtk), dilepas bila longgar; sinyal LEMAH menjepit batas (unduh <= 1 Mbps, unggah <= 256 kbps) |
| `vpn/` (`ShapingCore`, `TcpFlow`, `TokenBucket`) | VPN lokal tanpa server: relay TCP/UDP userspace yang membatasi laju unggah dan unduh semua aplikasi *kecuali* PingGuard dan game terpilih |
| `TcpProber` | RTT = TCP handshake ke 1.1.1.1:443 lewat soket yang terikat per-jaringan (Wi-Fi & seluler diukur bersamaan) |

## Pembatas trafik latar (VPN lokal)
1. Aktifkan sakelar **Batasi trafik latar** dan setujui dialog VPN sistem (sekali). Pilih game lewat **Game dikecualikan**.
2. Game terpilih dan PingGuard dikecualikan dari terowongan (`addDisallowedApplication`): paket game tidak disentuh, dan probe latensi lewat jalur fisik yang sama dengan antrean sehingga bufferbloat terlihat.
3. Saat pemantauan berjalan, `RateGovernor` membaca *delay antrean* (latensi cepat dikurangi lantai persentil-10 dari ~300 sampel) lalu memasang batas pada token bucket unggah/unduh.
4. Unggah dibatasi lewat jendela terima TCP (backpressure ke aplikasi, tanpa membuang paket); unduh lewat pembacaan soket server yang dipacu token. UDP selain DNS dibuang bila melebihi batas.

## Batasan jujur
- Hanya trafik **IPv4** yang melewati terowongan; trafik IPv6 aplikasi lain tidak ikut dibatasi.
- Tumpukan TCP userspace-nya minimal (tanpa window scaling/SACK, retransmit go-back-N); throughput tinggi (>100 Mbps) belum diuji.
- Daftar game hanya berlaku saat terowongan dibangun; mengubahnya membangun ulang terowongan (koneksi aplikasi lain putus sesaat).
- Pembatas hanya aktif selama pemantauan berjalan (pengatur laju ada di engine).
- Kode Android/Compose (`MainActivity`, service) belum pernah dikompilasi penuh di lingkungan pembuatan ini; logika inti (domain, engine, vpn) diuji dengan JUnit di JVM.
- Aplikasi tidak menguatkan sinyal radio dan tidak memangkas latensi paket game secara langsung.
- Angka "latensi stabil" adalah angka yang diperhalus untuk tampilan dan keputusan; ping mentah tetap ditampilkan.
- Mode Wi-Fi latensi rendah hanya berpengaruh saat layar menyala dan aplikasi di depan (aturan Android).
- Trafik latar hanya terdeteksi lewat heuristik (throughput perangkat tinggi + risiko lonjakan tinggi).

## Menjalankan
Buka folder ini di Android Studio (Koala atau lebih baru), tunggu Gradle sync, lalu Run.
Tes (domain, engine, relay VPN): `./gradlew :app:testDebugUnitTest`.
