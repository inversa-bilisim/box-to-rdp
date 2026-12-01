# Marka varlıkları

Kaynak dosyalar. Buradakiler **APK'ya girmez**; mağaza ve sürüm sayfaları içindir.

| Dosya | Ölçü | Nerede kullanılır |
|---|---|---|
| `mark-1024.png` | 1024×1024, saydam | İşaret. APK'daki kopyası `app/src/main/res/drawable-nodpi/ic_mark.png`, uyarlanabilir simgenin ön plan katmanı |
| `banner-1280.png` | 1280×720 | TV banner'ı (mağaza listelemeleri) |

APK içindeki banner `app/src/main/res/drawable-xhdpi/banner.png`, **320×180** (Android TV'nin
istediği ölçü). 0.33'e kadar flavor başına ayrı banner vardı; Pro'nunki kaldırıldı.

Arka plan rengi: **#0B1E2D** (`@color/ic_launcher_background`).

Renk hikâyesi: kutu yeşil → monitör mavi; yazıda "Box" yeşil, "to" beyaz, "RDP" mavi.

## Banner düzeni (2026-09-22'de yenilendi)

İşaret üstte ve büyük, yazı altında. Önceki düzende ikisi yan yanaydı ve TV ana ekranındaki
320×180'lik ölçüde işaret küçük kalıyordu.

**İşaret bu turda değişmedi** — `mark-1024.png` bayt bayt aynı kaldı, dolayısıyla uyarlanabilir
simge de aynı. İçerik tuvalin %60,6'sı (genişlik) × %29,2'si (yükseklik), köşe alfası 0,
piksellerin %92,8'i saydam: %66,7'lik güvenli alana sığıyor, ön plan katmanı ölçekleme istemiyor.
