> **АвтоЩит Experimental 0.1.3-alpha** · [Установка, изменения и результаты тестирования](EXPERIMENTAL.md). Для отдельного APK используйте `-PexperimentalApp`.

# АвтоЩит (`ru.avtoshield.vpn`)

Автономный Android-клиент раздельной маршрутизации трафика (Android 10+, `arm64-v8a`) с **индивидуальным подбором сервера для каждого приложения**, автодетектом **режима WL (БС)**, встроенной **per-domain TLS-адаптацией** (без root) и опциональной поддержкой **ядерного `nfqws`** при наличии root.

> **Ранняя альфа-версия (`v0.1.2-alpha`):** скачать готовый APK (`arm64-v8a`, `debug`) можно на странице **[Releases](https://github.com/gtx225/AvtoShield/releases/tag/v0.1.2-alpha)**. Проект активно дорабатывается.

## Ключевые возможности

1. **Индивидуальный маршрут и сервер для каждого приложения**
   - Один процесс **`xray-core`** (`26.3.27`) с множеством горячих outbound-ов + userspace **gVisor netstack** (`TUN`).
   - Определение владельца каждого TCP/UDP-соединения через `ConnectivityManager.getConnectionOwnerUid` + извлечение TLS SNI / HTTP Host и кеш DNS IP→домен.
   - Двумерная матрица самообучения `(packageName, routeId) -> ScoreRecord` (отдельные баллы, задержки, кулдауны и статистика для каждого приложения).
   - Лестница выбора маршрута:
     1. Ручное правило пользователя (`Авто` / `Всегда DIRECT` / `TLS-тюнинг` / `Авто-VPN` / `Свой сервер` / `Блокировать`).
     2. Исключения LAN (`10/8`, `172.16/12`, `192.168/16`) и Tailscale (`100.64/10`) — всегда `DIRECT`.
     3. Локальные сервисы и домены (VK, MAX, Госуслуги, банки, `.ru/.рф`) — сначала `DIRECT`.
     4. Сервисы с чувствительностью к TLS (YouTube, Discord) — `TLS-тюнинг` в обычной сети.
     5. Регионально-чувствительные сервисы (Gemini, ChatGPT, Claude) — сразу `VPN` с проверкой ответа на геоблок.
     6. Остальные приложения — пробуем `DIRECT` → `TLS-тюнинг` → лучший `VPN`-сервер.

2. **Режим WL (БС)**
   - Автодетект по матрице проб с гистерезисом: локальные узлы доступны + обычные зарубежные/DNS недоступны → переход в `WL`.
   - Во время WL:
     - Встроенная TLS-адаптация и root `nfqws` **автоматически ставятся на паузу**.
     - Локальные приложения остаются `DIRECT`.
     - Остальные переключаются на WL-проверенные серверы (приоритет по тегам `WL`/`БС`).
     - Зарубежный DNS уходит строго через WL-туннель.
   - При возвращении обычной сети (или переходе на Wi-Fi) приложение автоматически возвращается в `NORMAL`.
   - Ручной переключатель на главном экране: `Авто` / `Обычный` / `WL`.

3. **Встроенная TLS-адаптация (per-domain)**
   - **Без root (по умолчанию):** userspace multi-strategy engine в Go (`tlsrec-sni`, `split-sni`, `split-midsld`, `tlsrec-1`, `tlsrec-5`, `combo-tlsrec-split-sni`, `oob-1`, `oob-midsld`, `fake-ttl2/3-split`, `disorder-sni`) + подавление QUIC (`UDP 443`) для YouTube.
   - **Автоподбор стратегии отдельно для `(сеть, домен)`** — свои стратегии для Wi-Fi и мобильной сети, отдельно для YouTube, `googlevideo.com`, Discord и произвольных доменов.
   - **С root (`su`):** опциональный `RootNfqwsManager` запускает внешний бинарник `nfqws` (TCP 443 + настраиваемые UDP-порты) и ставит его на паузу во время WL.

4. **Универсальные подписки**
   - Happ / Xray JSON массивы (`[{outbounds, remarks}]`) — полная совместимость с VLESS Reality / XHTTP / Vision / VMess / Trojan / Shadowsocks.
   - Base64 и plaintext-списки (`vless://`, `vmess://`, `trojan://`, `ss://`, `hy2://` — Hysteria2 парсится с пометкой под будущий адаптер `sing-box`/`hysteria2`).
   - Несколько подписок одновременно, настраиваемая отправка `x-hwid` (`SHA-256` от `ANDROID_ID`), fallback-загрузка подписки через рабочий VPN-outbound.
   - **Никаких зашитых ссылок/ключей в APK** — подписка добавляется или импортируется пользователем при первом запуске.

5. **Архитектура движков**
   - Общий интерфейс `engine.ProxyEngine` (Go) и `ProxyEngineBackend` (Kotlin) позволяет подключить `sing-box` / `hysteria2` рядом с `xray-core` без переписывания «Мозга» или UI.

## Структура проекта

```
AvtoShield/
├── core-go/                          # Нативное Go-ядро (Xray + gVisor TUN + DPI AutoTuner + Probe)
│   ├── pkg/engine/                   # Интерфейс ProxyEngine и реестр движков
│   ├── pkg/xray/                     # Единый multi-outbound XrayEngine с hot Add/RemoveHandler
│   ├── pkg/dpi/                      # Per-domain userspace DPI-desync + AutoTuneDomain
│   ├── pkg/sniff/                    # TLS ClientHello SNI / midSLD, HTTP Host, DNS, RU-домены
│   ├── pkg/tun/                      # gVisor netstack TUN + Split-DNS + телеметрия
│   ├── pkg/probe/                    # HTTP/TLS-пробы + детектор геоблока (Gemini)
│   ├── pkg/protect/                  # Хуки VpnService.protect(fd), resolveApp, selectRoute
│   ├── cmd/cshared/                  # CGO c-shared экспорт -> libavtoshield.so
│   └── build_android.sh              # Кросс-сборка arm64-v8a (NDK r26d, 16KB page alignment)
└── app/                              # Android-приложение (Kotlin + Jetpack Compose + Material 3 Dark)
    ├── src/main/jni/jni_bridge.c     # Лёгкий C JNI-мост -> libavtoshield_jni.so
    ├── src/main/java/ru/avtoshield/vpn/
    │   ├── brain/                    # SeedRules, ScoreMatrix, WhitelistDetector, TelemetryEvaluator, RoutePlanner, BrainController
    │   ├── subscription/             # SubscriptionParser, SubscriptionFetcher (x-hwid)
    │   ├── engine/                   # ProxyEngineBackend, GoCoreNative, RootNfqwsManager
    │   ├── vpn/                      # AvtoShieldVpnService, TileService, BootReceiver
    │   ├── data/                     # JsonStore (атомарное хранение в filesDir)
    │   └── ui/                       # HomeScreen, AppsScreen, ServersScreen, SettingsLogScreen
    └── src/test/                     # JVM юнит-тесты (JUnit 5)
```

## Сборка

```bash
# 1. Собрать Go-ядро и JNI-мост под android/arm64 + прогнать Go-тесты
cd core-go && go test -v ./... && ./build_android.sh && cd ..

# 2. Прогнать Android JVM-тесты и собрать debug APK
./gradlew testDebugUnitTest assembleDebug

# 3. Установить на подключённый телефон
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Лицензии и используемые библиотеки

Собственный код **АвтоЩит (AvtoShield)** распространяется по лицензии **[MIT](LICENSE)**.

В проекте используются открытые зависимости (их исходные файлы не модифицируются):
- **[XTLS/Xray-core](https://github.com/XTLS/Xray-core)** (`v1.260327.0`) — **MPL-2.0**
- **[SagerNet/gvisor](https://github.com/SagerNet/gvisor)** / **[google/gvisor](https://github.com/google/gvisor)** — **Apache-2.0**
- **AndroidX / Jetpack Compose / Kotlinx Coroutines & Serialization** — **Apache-2.0**
- **JUnit 5** (только для тестов) — **EPL-2.0**

Опциональный внешний бинарник **`nfqws`** **не входит** в состав APK и не распространяется с проектом — используется только если пользователь самостоятельно разместил его на устройстве и включил root-режим.
