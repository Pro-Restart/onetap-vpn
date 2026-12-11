# OneTap VPN — статус после разбора и исправлений

## Что было исправлено в этой версии

### 1. LinkParser — баг с распознаванием ссылок
В предыдущей сборке `detect()` был написан как цепочка `if/else if`, где при
УДАЧНОМ совпадении почти всех протоколов (vless/vmess/trojan/ss/ssr/hysteria*/
tuic/wg/amnezia) код по ошибке прыгал туда же, куда и при полном
несовпадении — то есть возвращал `null`. Реально работала только ветка
`tt://`. Найдено дизассемблированием байткода `classes6.dex` (метод
`LinkParser.detect`) — см. историю анализа.

Исправлено: переписано через `when`, где каждая ветка сразу возвращает
готовый профиль — структурно невозможно перепутать местами.

### 2. Подключение не устанавливалось
Причина: `libtrusttunnel_android.so` не была подключена как нативная
библиотека в проект, а `TrustTunnelEngine.connect()` был заглушкой,
бросающей `IllegalStateException` сразу при вызове (подтверждено —
байткод метода начинается с `new-instance IllegalStateException`).
Кроме того, ни в одном месте кода не вызывался
`VpnService.Builder().establish()` — то есть даже при рабочем движке
TUN-интерфейс не создавался.

Исправлено:
- `libtrusttunnel_android.so` (arm64-v8a) добавлена в `jniLibs/`
- Написан класс `com.adguard.trusttunnel.VpnClient` с точными сигнатурами
  методов, извлечёнными из `classes.dex` оригинального TrustTunnel-приложения
  (см. `vpn/trusttunnel/TrustTunnelNative.kt`)
- `TrustTunnelEngine` теперь реально создаёт TUN через
  `VpnService.Builder().establish()` и передаёт дескриптор в нативный движок

## Статус по протоколам после исправлений

| Протокол | Статус |
|---|---|
| **TrustTunnel** | Должен заработать — полная реализация на основе реверс-инжиниринга. Требует проверки на реальном сервере (адресация TUN — `10.64.0.2/32`, full-tunnel маршрут — **предположение**, не вычитано из оригинального кода, см. комментарии в `TrustTunnelEngine.kt`) |
| **AmneziaWG** | Работает для конфигов в виде текста `[Interface]/[Peer]`. Компактные ссылки `wg://`/`amnezia://` — **не реализовано**, требуют отдельного реверса формата кодирования |
| **Mihomo** | VLESS Reality, Hysteria2 и Mieru из URI и Clash/Mihomo YAML. Для подключения требуется `app/libs/mihomo.aar`. |
| **FreeTurn** | Direct и VK Relay доступны для приёмки в debug-сборке на ARM. |

## FreeTurn

Режимы «WireGuard · Самый быстрый» и «Обход белых» доступны в Debug и Release для `arm64-v8a` и `armeabi-v7a`. Для «Обхода белых» требуется VK-сессия. Откройте «VK» в меню, чтобы войти или импортировать cookies своего аккаунта. Для сброса остановите туннель и выберите «Выйти из аккаунта».

При сборке Gradle загружает официальный `freeturn.aar` и сверяет SHA-256 с `app/build.gradle.kts`. Для офлайн-сборки положите AAR закреплённой версии в `app/build/freeturn/<версия>/freeturn.aar`. [Ядро FreeTurn](https://github.com/hackdiaz-dev/free-turn-proxy) · [Android-референс](https://github.com/hackdiaz-dev/turn-proxy-android)

FreeTurn запускает ядро в отдельном процессе. Перед переключением OneTap запрашивает остановку и ждёт подтверждения завершения процесса. Профиль `freeturn://` требует версию, провайдера и `peer`. Для подключения обоих режимов нужен WG/AWG-конфиг. Для Relay также нужен звонок ВК. Если `vk` или `wg` отсутствуют, приложение предложит ввести их перед подключением. Одна ссылка на звонок профиля не создаёт.

### Сборка с Mihomo

Workflow `Build Mihomo Android AAR` публикует `mihomo.aar` и его SHA-256. После проверки суммы положите AAR в `app/libs/mihomo.aar`. Для категорий RoscomVPN нужен AAR, собранный из моста с поддержкой файловых MRS. При старом AAR, пустом или повреждённом кэше приложение использует встроенные правила. Файлы запрашиваются в фоне и применяются при следующем подключении.

## Важно перед тестированием

1. **Только arm64-v8a.** Библиотека TrustTunnel извлечена только под эту
   архитектуру — на устройствах с другим ABI работать не будет, пока не
   достанете остальные ABI (armeabi-v7a/x86_64) из оригинального APK.

2. **Адресация TUN для TrustTunnel — предположение.** В `TrustTunnelEngine.kt`
   используются общепринятые значения (10.64.0.2/32, full-tunnel, DNS
   1.1.1.1/8.8.8.8), а не вычитанная из `VpnServiceConfig.parseToml()` схема —
   это заняло бы отдельный цикл реверса TOML-конфига. Если подключение
   не пойдёт — первым делом смотрите `onConnectionInfo` в логах (Logcat,
   тег `TrustTunnelEngine`), там должна быть диагностика от самой библиотеки.

3. **verifyCertificate сейчас всегда возвращает true** — это TODO по
   безопасности, а не финальное решение. Стоит доработать перед реальным
   использованием.

## Структура

```
app/src/main/java/com/onetapvpn/
├── model/Models.kt              — Engine enum, ServerProfile
├── parser/LinkParser.kt         — исправленный парсер ссылок
├── vpn/trusttunnel/
│   └── TrustTunnelNative.kt     — воссозданный JNI-мост (package
│                                   com.adguard.trusttunnel — совпадает
│                                   с оригиналом, это обязательно для JNI)
├── engine/
│   ├── VpnEngine.kt             — общий интерфейс
│   ├── TrustTunnelEngine.kt     — рабочая реализация
│   ├── AmneziaWgEngine.kt       — официальный WireGuard-android
│   ├── XraySingboxEngine.kt     — честная заглушка
│   ├── FreeTurnEngine.kt        — состояния FreeTurn и подтверждение остановки
│   ├── FreeTurnWorkerService.kt — ядро FreeTurn в отдельном процессе
│   └── AppVpnService.kt         — исправленный VpnService
├── dispatcher/EngineDispatcher.kt
└── ui/MainActivity.kt           — добавлен обязательный VpnService.prepare()
```

### Подписанный выпуск

`./gradlew assembleRelease` собирает отдельные файлы `app-arm64-v8a-release.apk` и `app-armeabi-v7a-release.apk` в `app/build/outputs/apk/release/`. Для современных ARM-смартфонов выбирайте `arm64-v8a`, для 32-битных ARM-устройств — `armeabi-v7a`. Без внешнего ключа локальная сборка создаёт и переиспользует отдельный ключ в Gradle User Home. Для подписи постоянным ключом доступны `keystore.properties` (storeFile, storePassword, keyAlias, keyPassword) или переменные `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`. Обновление установленного APK требует той же подписи.

Workflow **Build signed OneTap VPN release** запускается при пуше тега vX.Y.Z, вручную для существующего тега или по вызову из workflow обновления SDK. В GitHub Secrets задаются `RELEASE_KEYSTORE_BASE64`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`, `GPR_USER` и `GPR_KEY`. Workflow собирает мост Mihomo, проверяет изоляцию и подпись, затем публикует в Releases `OneTapVPN-<tag>.apk` для ARM64 и `OneTapVPN-<tag>-armeabi-v7a.apk` для 32-битных ARM-устройств.

Workflow **Update Android SDK** проверяет стабильный релиз Android-референса ежедневно и по ручному запуску с `main`. Пока Android-референс публикует только APK, workflow берёт SDK из стабильного релиза ядра. После проверки SHA-256, изоляции, JVM-тестов и релизной сборки он увеличивает `versionCode` и патч-версию, отправляет одним пушем коммит в `main` и аннотированный тег, затем вызывает workflow подписанного релиза. При сбое проверки кандидата он обновляет Issue с меткой `sdk-update-failed` и ссылкой на запуск.

Для локальной сборки `v1.0.1`, предназначенной для обновления опубликованного APK, передайте `-PonetapReleaseVersionCode=1000001`. GitHub Actions вычисляет этот код из тега автоматически.

Чтобы установить следующий выпуск на телефоне, откройте «Меню → Обновления» и нажмите «Скачать и установить». Приложение подберёт APK, а Android запросит подтверждение установки и, при необходимости, разрешение на установку из этого источника.

### Файлы конфигурации .otvpn

На ПК откройте [локальный генератор](tools/bundle-builder.html) в браузере или установите зависимости CLI командой `python -m pip install -r tools/requirements.txt`. Бандл создаётся локально.

```sh
python tools/build_bundle.py profiles.txt --output config.otvpn
python tools/build_bundle.py profiles.txt --password --output private.otvpn
```

Для импорта выберите «Загрузить файл» в приложении. Общий ключ позволяет открыть файл в один тап, а для защиты содержимого используйте пользовательский пароль. [Формат OTVPN1](tools/design.md).
