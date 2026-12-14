# Stream ID Repo (CloudStream 3)

Repository ekstensi CloudStream 3 buatan sendiri untuk streaming konten berbahasa Indonesia.

## Daftar Ekstensi

| Ekstensi | Bahasa | Kategori | Sumber |
| :--- | :---: | :--- | :--- |
| **Kuronime** | `id` | Anime, AnimeMovie, OVA | `https://kuronime.sbs` |

---

## Cara Menggunakan di CloudStream 3

Setelah repository ini di-push ke GitHub dan workflow GitHub Actions selesai berjalan:

1. Buka aplikasi **CloudStream 3**.
2. Masuk ke **Settings (Pengaturan)** > **Extensions (Ekstensi)** > **Add Repository**.
3. Isi:
   - **Repository Name**: `Stream ID Repo`
   - **Repository URL**:
     ```text
     https://raw.githubusercontent.com/hadyandh/StreamId/builds/repo.json
     ```
4. Tekan **Add / Download**, lalu instal ekstensi **Kuronime**.

---

## Setup Pertama Kali di GitHub

1. Buat repository baru di GitHub dengan nama `StreamId`.
2. Buka **Settings > Actions > General** pada repository GitHub Anda:
   - Pilih **Allow all actions and reusable workflows**.
   - Pada bagian **Workflow permissions**, pilih **Read and write permissions** lalu klik **Save**.
3. Push kode dari folder ini ke branch `main`:
   ```bash
   git init -b main
   git add .
   git commit -m "Initial StreamId repo with KuronimeProvider"
   git remote add origin https://github.com/hadyandh/StreamId.git
   git push -u origin main
   ```
4. GitHub Actions akan otomatis mem-build file `.cs3`, `plugins.json`, dan `repo.json` ke branch `builds`.

---

## Build Lokal (Windows)

```powershell
.\gradlew.bat make makePluginsJson
```

Hasil build akan tersedia di:
- `KuronimeProvider\build\KuronimeProvider.cs3`
- `build\plugins.json`
