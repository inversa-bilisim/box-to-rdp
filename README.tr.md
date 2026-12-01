# Box to RDP

**Ucuz bir Android TV kutusunu Uzak Masaüstü ince istemcisine çevirir.**

Box to RDP, bir Windows bilgisayara ya da terminal sunucusuna RDP ile bağlanır. Windows'un kendi
`mstsc`'si gibi hissettirmeyi amaçlar: kutuya monitör, klavye ve fare takın, Windows'ta çalışın.
Kutu az elektrik harcar, bir thin client'ın çok küçük bir kısmına mal olur ve açıldığında doğrudan
uzak masaüstüne başlayabilir.

[English](README.md)

## Özellikler

- **Windows tuşları çalışır.** Windows tuşu, Alt+Tab ve F tuşları Windows'a gider. Bu tuşları
  normalde kendine ayıran Google TV'de de.
- **Hızlı görüntü.** [FreeRDP](https://www.freerdp.com/) 3 üzerine kuruludur. Ekran native koddan
  doğrudan görüntüye çizilir.
- **USB bellek.** Kutuya takılan bellek Windows'ta `\\tsclient\USB` olarak görünür. Oturum
  sırasında takılan bellek de yeniden bağlanmadan eklenir.
- **Ses:** Windows'un sesi kutudan (HDMI) çalar.
- **Oturumunuz kalır.** Ağ koparsa uygulama kendiliğinden aynı Windows oturumuna yeniden bağlanır.
  Uygulamadan çıkmak oturumu kapatmaz: siz dönene kadar Windows oturumu açık tutar.
- **Kutuyla birlikte başlar** (isteğe bağlı): kutu açılınca kendiliğinden açılacak bağlantıyı seçin.
- **Bağlantılar ve kullanıcılar.** Kayıtlı bağlantılar, son ekranın resmiyle kutucuk olarak
  görünür. Bir kullanıcı birden çok bağlantıda kullanılabilir; değişen Windows parolası yalnız bir
  kez girilir. Bağlantı şablonları sık kullandığınız ayarları tutar. Parolalar Android Keystore ile
  şifrelenir.
- **Sunucu sertifikası denetlenir.** İlk bağlantıda sunucunun parmak izini `mstsc`'deki gibi
  onaylarsınız.
- **Masa başı ya da televizyon.** Masa başında menüler küçüktür, klavye ve fareyle kullanılır.
  Televizyonda büyüktür, kumandayla kullanılır. Menü boyutu ayarlanabilir.
- Arayüz **Türkçe ve İngilizce**.

## Yapmadıkları

- **Yazıcı.** Ağ yazıcılarını doğrudan Windows'a ekleyin. USB yazıcılar
  [USB Nexus](https://github.com/inversa-bilisim/usb-nexus) ile paylaşılabilir.
- **Akıllı kart ve e-imza.** Yönlendirilmez. Bunlar da USB Nexus ile paylaşılabilir.
- **Diğer USB aygıtları** (ham USB yönlendirme) desteklenmez.
- **Pano, mikrofon, çoklu monitör, RD Gateway.** 1.0'da yok.
- **NTFS biçimli USB belleğe yazma.** Deneme kutusunda NTFS bellekler salt okunurdur. Windows'tan
  yazmak için belleği **exFAT** ya da FAT32 olarak biçimlendirin. Başka kutularda durum farklı
  olabilir.
- Uygulama klavye, fare ve kumanda için yapılmıştır. Telefon ve tablette çalışır ama dokunmatik
  kullanım için tasarlanmamıştır.

## Gerekenler

- Android 8.0 ya da yenisi, ARM (`armeabi-v7a` ya da `arm64-v8a`). Tek APK ikisini de kapsar.
- Bir RDP sunucusu: Uzak Masaüstü açık bir Windows Pro / Enterprise / Server ya da Thinstuff XP/VS
  Server gibi bir terminal sunucusu. Ağ Düzeyinde Kimlik Doğrulama (NLA, Windows varsayılanı)
  desteklenir.
- Kurulum ve aşağıdaki tek seferlik izinler için
  [`adb`](https://developer.android.com/tools/releases/platform-tools) olan bir bilgisayar.
- Önerilen: klavye ve fare, kablolu ağ bağlantısı.

**Denendiği kutu:** Amlogic S905X5M işlemcili bir Google TV kutusu, Android 14 (32-bit). 64-bit
sürüm henüz bir cihazda denenmedi. Deneyenlerin bildirimleri değerlidir.

**Kutu seçerken:**
- 64-bit Android çalıştıranı tercih edin.
- `adb` ile verilen izinlerin yeniden başlatmadan sonra korunduğunu denetleyin. Bazı kutular unutuyor.
- Ethernet girişi işe yarar.

## Kurulum

1. Kutuda **Geliştirici seçenekleri**ni ve **USB hata ayıklama**yı açın. Google TV'de: Ayarlar →
   Sistem → Hakkında → "Android TV OS derlemesi"ne yedi kez tıklayın, sonra Ayarlar → Sistem →
   Geliştirici seçenekleri. Çoğu kutu bundan sonra ağ üzerinden 5555 numaralı bağlantı noktasında
   `adb` kabul eder. Bazılarında ayarın adı "Ağ üzerinden hata ayıklama" ya da "Kablosuz hata
   ayıklama"dır.
2. [Sürümler](../../releases) sayfasından `BoxToRDP-<sürüm>.apk` dosyasını indirin.
3. Bilgisayardan:

   ```
   adb connect <kutunun IP adresi>:5555
   adb install -r BoxToRDP-<sürüm>.apk
   ```

4. Tek seferlik izinleri verin (sonraki bölüm), sonra kutuda **Box to RDP**'yi açın.

Güncellemeler de aynı yolla, `adb install -r` ile kurulur. Bağlantılar ve izinler korunur.

### Tek seferlik izinler

Android TV bu izinleri ekranda sunmaz, bu yüzden `adb` ile bir kez verilir. Uygulama bunlar olmadan
da çalışır, ama daha az şey yapabilir.

```
# Google TV'de Windows tuşu, Alt+Tab ve F tuşları
adb shell pm grant tr.inversa.boxtordp android.permission.WRITE_SECURE_SETTINGS

# Windows'tan USB belleğe yazma (okumak için gerekmez)
adb shell appops set tr.inversa.boxtordp MANAGE_EXTERNAL_STORAGE allow

# Kutuyla birlikte başlama, bunu engelleyen kutularda
adb shell appops set tr.inversa.boxtordp SYSTEM_ALERT_WINDOW allow
```

Bu izinleri kutunun ayar ekranından değil, `adb` ile verin: bazı kutularda ekrandan verilen izin
yeniden başlatmada kayboluyor. İzinleri verdikten sonra uygulamayı (ya da kutuyu) yeniden başlatın.

**İlk izin hakkında:** Windows tuşu ve F tuşları bir erişilebilirlik servisiyle yakalanır. Servis
yalnız uzak oturum ekrandayken çalışır, oturumdan çıkınca kendini kapatır: açık bırakılan bir
erişilebilirlik servisi Google TV ana ekranını bozuyor. Bu izin, uygulamanın servisi kendisinin
açıp kapatmasını sağlar.

## Kullanım

- **İlk açılış:** **Masa başında** ya da **Televizyonda** seçin. Sonra Ayarlar'dan ve menü
  çubuğundan değiştirebilirsiniz.
- **Yeni bağlantı:** sunucu adresini girin, ayarları seçin, kullanıcıyı seçin ya da girin. Kayıtlı
  parola yoksa bağlanmadan önce sorulur.
- **Bağlantı kutucuğunda:** OK ya da tıklama bağlanır. OK'u bir saniye basılı tutun ya da ⋮'ye
  basın: düzenle, çoğalt, taşı, sil ya da kutu açılınca açılacak bağlantı yap.
- **Oturumda:** oturum çubuğunu açmak için **sağ Ctrl + sağ Shift**'e birlikte ya da kumandanın
  **Menü** tuşuna basın. İçinde Ctrl+Alt+Del, klavye düzeni, ayarlar, bağlantıyı kes ve kapat
  var. Esc Windows'a gider. Kumandanın Geri tuşu Android'e döner, oturum sunucuda açık kalır.
- **Klavye düzeni:** düzeni Windows uygular, bağlantı başına seçilir: Türkçe Q/F, İngilizce
  (ABD/BK), Fransızca, Belçika, Almanca, İspanyolca ya da İtalyanca. Yeni bağlantı, kutunun
  bölgesine göre tahmin eder.

## Sunucu notları

- Varsayılan görüntü kipi (`progressive`) sunucuda hiçbir ayar istemez.
- H.264 kipleri (`avc420` / `avc444`) sunucuda iki grup ilkesi ister (`gpedit.msc`; Türkçe
  Windows'ta adlar çevrilmiş görünür): Computer Configuration → Administrative Templates → Windows
  Components → Remote Desktop Services → Remote Desktop Session Host → Remote Session Environment:
  - "Prioritize H.264/AVC 444 graphics mode for Remote Desktop connections"
  - "Configure H.264/AVC hardware encoding for Remote Desktop connections"

  Daha hızlı olup olmadıkları kutunun donanım video çözücüsüne bağlıdır. Deneme kutusunda
  `progressive` daha akıcıydı.

## Kaynaktan derleme

Linux x86-64'te derlenir. Derlemenin gerektirdiği her şey `toolchain/` altına indirilir, sisteme
bir şey kurulmaz.

```bash
./toolchain-setup.sh          # bir kez: JDK 17, Android SDK + NDK, FreeRDP kaynağı (~5 GB)
. ./env.sh
for abi in armeabi-v7a arm64-v8a; do
  native/build-native.sh $abi # OpenSSL + FreeRDP (uzun sürer; yalnız onlar değişince)
  native/build-jni.sh $abi    # uygulamanın native kütüphanesi
done
./gradlew --no-daemon :app:assembleRelease
```

APK `app/build/outputs/apk/release/` altına yazılır. İmzalama anahtarı olmadan imzasız çıkar:
kendi anahtarınızla imzalayın (`apksigner`) ya da debug imzalı bir APK için `:app:assembleDebug`
derleyin. Başka bir anahtarla imzalanmış APK resmî sürümün üstüne kurulamaz. Önce resmî
uygulamayı kaldırın.

| Yol | İçerik |
|---|---|
| `app/` | Android uygulaması: Kotlin (`tr.inversa.boxtordp`) ve JNI köprüsü (`src/main/cpp/boxtordp.c`) |
| `native/build-native.sh` | OpenSSL ve FreeRDP'yi Android için derler |
| `native/build-jni.sh` | `libboxtordp.so`'yu derler, kütüphaneleri `app/src/main/jniLibs/` altına toplar |
| `native/patches/` | Derlemeden önce FreeRDP kaynağının üzerine kopyalanan değiştirilmiş dosyalar |
| `brand/` | Simge ve banner kaynakları |

Kod yorumları zaman zaman bir tasarım günlüğüne (`TASARIM.md`) ve deneme sürümlerine (0.xx) atıf
yapar. O günlük iç geliştirme deposunda tutulur, yayımlanmaz.

## Katkı

Hata bildirimleri ve öneriler [Issues](../../issues) bölümüne. Lütfen kutu modelini ve Android
sürümünü yazın. Katkıların lisansı GPLv3 ile uyumlu olmalıdır. Yalnız GPLv2 lisanslı kod
alınamaz.

## Lisans

Copyright (C) 2026 Inversa

Box to RDP özgür yazılımdır: **GNU Genel Kamu Lisansı sürüm 3 ya da (tercihinize göre) daha
sonraki bir sürümü** altında dağıtabilir ve/veya değiştirebilirsiniz. Metni [LICENSE](LICENSE)
dosyasındadır. Hiçbir garantisi yoktur.

Üçüncü taraf bileşenler (FreeRDP, WinPR ve OpenSSL, hepsi Apache 2.0) [NOTICE](NOTICE) dosyasında
listelenir.

"Box to RDP" adı ve logosu lisansın kapsamında değildir. Bir çatal yayımlarsanız başka bir ad ve
simge kullanın.
