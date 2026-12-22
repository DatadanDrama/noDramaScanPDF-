# Panduan Build APK `noDramaScanPDF` Langsung dari HP (Tanpa PC!)

Proyek ini sudah disiapkan **lengkap** dengan:
- **Package ID:** `com.datadandrama.nodramascanpdf`
- **Ikon Aplikasi:** Sudah terpasang otomatis di semua ukuran (`mipmap-mdpi` s/d `mipmap-xxxhdpi` versi kotak & bulat).
- **Mesin Scanner:** Google ML Kit Document Scanner `16.0.0` (`SCANNER_MODE_FULL`) — auto-crop tepat di tepi kertas, lurus 90° anti-mleyot, hapus bayangan/noda/jari, filter Magic Color & B&W, multi-halaman hingga 30 halaman, dan export PDF langsung.
- **UI Studio Edition:** Jetpack Compose Material 3 dark theme, simpan riwayat PDF lokal di HP (100% offline), rename, hapus, buka, & bagikan ke WhatsApp/Google Drive.
- **GitHub Actions Workflow:** `.github/workflows/build-apk.yml` (sudah menggunakan Gradle 8.10.2 otomatis — tidak perlu `gradlew.jar`).

## Langkah Build APK dari HP (Sekitar 5 Menit)

1. **Ekstrak file ZIP** ini di HP (gunakan aplikasi *ZArchiver* atau *File Manager*).
2. **Buat Repository Baru di GitHub** (lewat browser Chrome di HP → https://github.com/new):
   - Beri nama repository: `noDramaScanPDF`
   - Pilih **Public** (agar kuota GitHub Actions gratis tidak terbatas)
   - Klik **Create repository**.
3. **Upload seluruh isi folder hasil ekstrak ke GitHub:**
   - Pada halaman repo, ketuk **uploading an existing file** (atau tombol **Add file → Upload files**).
   - Pastikan **folder tersembunyi `.github/workflows/build-apk.yml`** ikut ter-upload!
   - *Tips dari HP:* Karena uploader browser HP kadang melewatkan folder yang diawali titik (`.github`), kamu bisa membuatnya manual dengan klik **Add file → Create new file**, ketik nama file:
     `.github/workflows/build-apk.yml`
     lalu salin-tempel isi file `build-apk.yml` dari ZIP.
   - Klik **Commit changes**.
4. **Tunggu Proses Build Otomatis (± 3–5 menit):**
   - Buka tab **Actions** di repository GitHub kamu.
   - Klik workflow **Build APK noDramaScanPDF** yang sedang berjalan (ikon kuning berputar).
   - Tunggu sampai berubah menjadi **centang hijau** ✅.
5. **Unduh & Pasang File APK ke HP:**
   - Gulir ke bawah pada halaman workflow yang centang hijau → bagian **Artifacts**.
   - Ketuk **`noDramaScanPDF-v2.0.0-APK`** untuk mengunduh file `.zip`.
   - Ekstrak file `.zip` tersebut → kamu akan mendapatkan **`noDramaScanPDF-v2.0.0.apk`**.
   - Ketuk file APK → izinkan **Instal dari sumber tidak dikenal** → selesai!
