# KayraLive

KayraLive, CloudStream için M3U/M3U8 ve Xtream Codes uyumlu Player API destekli canlı TV sağlayıcısıdır. TheDaddyLive yayınlarını çekmez. Varsayılan olarak iptv-org tarafından yayımlanan Türkçe kanal listesini kullanır; listeye eklenen yayınların bölgesel erişimi ve çalışırlığı değişebilir.

## Android TV kullanımı

Varsayılan olarak [iptv-org Türkçe yayın listesi](https://iptv-org.github.io/iptv/languages/tur.m3u) ve [belesplus listesi](https://raw.githubusercontent.com/sunarproje/support/refs/heads/main/belesplus.m3u) birleştirilir. Ayrıca verdiğin M3U bloğundaki 21 kanal, adları, grup bilgileri ve logo adresleriyle yerleşik listeye eklenir. Aynı yayın URL'si farklı kanal adıyla tekrarlanırsa iki kayıt da ayrı ayrı gösterilir. Yayınların erişilebilirliği ve çalışırlığı kaynaklara ve bölgeye göre değişebilir.

Eklenti ayarlarında birden fazla HTTPS M3U/M3U8 veya Xtream `get.php` adresi kullanabilirsin: her adresi ayrı satıra yaz. En fazla 10 kaynak kabul edilir. Xtream adresinde kullanıcı adı ve şifre cihazdaki özel ayarlarda saklanır; KayraLive önce `player_api.php` ile hesap durumunu, `get_live_categories` ile kategorileri ve `get_live_streams` ile canlı kanalları alır. Player API kullanılamazsa M3U `get.php` indirmesi yedek yöntem olarak denenir. HTTP yalnızca `kstv.us:8080` Xtream kaynağı için kabul edilir; HTTP kullanıcı adı/şifreyi şifrelemez. **Temizle** seçeneği varsayılan iki listeyi yeniden etkinleştirir. Yalnızca kullanım hakkına sahip olduğun yayınları ekle.

M3U kayıt biçimi:

```m3u
#EXTM3U
#EXTINF:-1 tvg-name="Channel Name" group-title="News",Channel Name
https://your-authorized-host.example/live/channel.m3u8
```

## Telefon/tablet ayarı

Android telefon veya tablette eklentinin ayar düğmesinden farklı bir HTTPS M3U/M3U8 listesi ekleyebilirsin. Bu ayar cihazda saklanır ve varsayılan depo listesinin önüne geçer. **Temizle** seçeneği varsayılan Kayra listesini yeniden etkinleştirir.

## Güvenlik ve sınırlar

- Genel M3U kaynakları HTTPS olmalıdır. HTTP Xtream girişi yalnızca `kstv.us:8080/get.php` adresi için kabul edilir; KSTV HTTP canlı yayın yolları da aynı sunucu/port ile sınırlıdır.
- HTTP yayınının sunucusu erişilemezse veya CloudStream/Android ağ güvenliği bağlantıyı engellerse oynatma gerçekleşmez. Token içeren bir URL'nin süresi dolduysa yayın sağlayıcısından güncel bağlantı gerekir.
- Adında veya grup bilgisinde açıkça 18+ / yetişkin ibaresi bulunan kanallar gizlenir.
- Korumalı API'lere veya oynatıcı doğrulamalarına müdahale etmez.
- Etiket filtresi yanlış etiketlenmiş içerikleri kesin olarak tanımlayamaz.
- Yalnızca kullanma hakkına sahip olduğun yayın listelerini ekle.
