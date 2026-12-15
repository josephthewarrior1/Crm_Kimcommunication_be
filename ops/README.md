# Pemulihan CRM setelah kehabisan memori

Khusus host aplikasi TAGTOG dengan Python 3.10+, Docker dan systemd. Pemeriksaan biasa hanya membaca status. Pemulihan memerlukan opsi `--recover` dan kedua label berikut pada API dan relay IAM.

* `io.tagtog.crm.oom-recovery=paired-v1`
* `io.tagtog.priority.commit` berisi commit yang sama untuk keduanya.

Timer memeriksa setiap 45 detik. Layanan induk harus aktif, API harus berhenti dengan `OOMKilled=true` dan kode 137, serta relay harus tetap berjalan dan mengacu ke ID API yang sama. Pemulihan membutuhkan 1,5 GiB RAM tersedia, jeda 5 menit dan maksimal dua percobaan per jam. Riwayat tersimpan di `/var/lib/tagtog-crm-oom-recovery/attempts.json`.

Saat rilis atau perawatan, pegang kunci eksklusif `flock /run/lock/tagtog-crm-deploy.lock` sepanjang proses atau hentikan timer dan tunggu pemeriksaan aktif selesai sebelum mengubah container. Skrip juga melewati kandidat rilis yang masih ada. Arsip lama berakhiran `-pre-<tanggal>`, `-before-*` atau `-failed-<tanggal>` hanya diabaikan bila berhenti.

Setelah API hidup, skrip memulai ulang relay jika namespace jaringan keduanya berbeda. Pemeriksaan meliputi namespace, port 8080, 8181, 18061 dan HTTP 401 anonim dari dua rute privat. Jika verifikasi gagal, periksa jurnal dan tangani secara manual. Skrip tidak mencoba memulai ulang API yang sudah berjalan dan tidak mengirim notifikasi.

## Instalasi opsional

Jalankan dari folder `ops` pada host yang sesuai. Pasang berkas LF sebagai root setelah meninjau target.

```sh
python3 -B test_crm_oom_recovery.py
install -m 0700 crm_oom_recovery.py /usr/local/libexec/tagtog-crm-oom-recovery.py
install -m 0644 tagtog-crm-oom-recovery.service tagtog-crm-oom-recovery.timer /etc/systemd/system/
systemd-analyze verify /etc/systemd/system/tagtog-crm-oom-recovery.{service,timer}
python3 -IB /usr/local/libexec/tagtog-crm-oom-recovery.py
systemctl daemon-reload
systemctl enable --now tagtog-crm-oom-recovery.timer
journalctl -u tagtog-crm-oom-recovery.service -n 20
```

Untuk menonaktifkan pemeriksaan berikutnya, jalankan `systemctl disable --now tagtog-crm-oom-recovery.timer`. Tunggu unit pemeriksaan yang sedang berjalan selesai sebelum rollback.
