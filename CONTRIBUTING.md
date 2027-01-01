# Panduan Kontribusi — StreamID

Terima kasih sudah tertarik membantu mengembangkan **StreamID**! Kontribusi dalam bentuk perbaikan domain provider, perbaikan extractor, optimasi kode, maupun penambahan ekstensi bahasa Indonesia baru sangat diterima.

---

## Cara Berkontribusi

### 1. Melaporkan Provider Error / Domain Berubah
Jika salah satu ekstensi tidak bisa memuat halaman, episode kosong, atau domain sumber berubah:
- Buka tab **[Issues](https://github.com/hadyandh/StreamId/issues/new/choose)**.
- Pilih template **Lapor Provider Error / Domain Berubah**.
- Sertakan nama ekstensi, pesan error (jika ada), dan domain baru apabila sudah mengetahuinya.

### 2. Mengajukan Pull Request (PR)
1. **Fork** repository ini ke akun GitHub Anda.
2. Buat branch baru untuk perubahan Anda:
   ```bash
   git checkout -b fix/update-domain-otakudesu
   ```
3. Lakukan perubahan pada folder provider terkait (misalnya `Otakudesu/src/main/kotlin/...`).
4. Naikkan angka `version` di file `<NamaProvider>/build.gradle.kts` setiap kali Anda mengubah logika provider agar pengguna CloudStream menerima pembaruan otomatis.
5. Jika mengubah domain utama (`mainUrl`), perbarui juga tabel sumber di `README.md`.
6. Pastikan build lokal berhasil tanpa error:
   - **Windows (PowerShell):**
     ```powershell
     .\gradlew.bat make makePluginsJson
     ```
   - **Linux / macOS:**
     ```bash
     ./gradlew make makePluginsJson
     ```
7. Commit perubahan Anda dengan pesan yang jelas dan buat **Pull Request** ke branch `main`.

---

## Konvensi Penambahan Provider Baru

- Buat folder baru di root repository dengan nama provider dalam format PascalCase (contoh: `NamaProvider/`). `settings.gradle.kts` akan mendeteksinya secara otomatis selama terdapat file `build.gradle.kts` di dalamnya.
- Gunakan `language = "id"` dan `authors = listOf("StreamID")` (atau tambahkan nama/handle GitHub Anda pada `authors`).
- Pastikan `tvTypes`, `description`, `status`, dan `iconUrl` diisi dengan benar di `build.gradle.kts`.
- Tambahkan provider baru ke daftar ekstensi pada `README.md`.
