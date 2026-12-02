# Дизайн миграции на Mihomo

## Context

`Engine.XRAY_SINGBOX` сейчас ведёт к отказу в `EngineDispatcher.prepare()`. Подготовка и запуск VPN разделены контрактом `PreparedVpnSession`, а `SessionController` координирует переключение и очистку. `AppVpnService` уже наследуется от Android `VpnService` и предоставляет контекст для создания TUN и защиты сокетов. FreeTurn поставляется в собственном Go AAR.

## Goals / Non-Goals

- Подключать только явно выбранный пользователем профиль Mihomo через существующий Android VPN и сохранять совместимость остальных движков.
- Поддерживать перечисленные в предложении форматы и протоколы. Поддержка других схем прежней заглушки, произвольных правил Clash, внешних providers и удалённого API ядра выходит за объём.

## Decisions

### 1. Источник ядра и контракт импорта

Закреплён публичный модуль `github.com/metacubex/mihomo` v1.19.34 (коммит `0455d0d28c4526937380505153e65a843d8612e8`) под GPL-3.0. Он предоставляет реализации протоколов и TUN. Свой Android-артефакт — `app/libs/mihomo.aar`. Целевые ABI доставки — `arm64-v8a` и `armeabi-v7a` для совместного сценария с FreeTurn. Их поддержку подтвердят сборка и проверки APK. Workflow также собирает `x86_64` для проверки Mihomo на эмуляторе. Версия модуля и его контрольная сумма закреплены в `mihomo-bridge/go.mod` и `go.sum`. Перед включением AAR в приложение проверить требования лицензии к распространению APK и доступности соответствующих исходников. [Модуль](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/go.mod#L1), [лицензия](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/LICENSE#L1)

- Сначала распознавать YAML как целый документ со списком `proxies:`, затем применять прежнее разделение только к спискам URI. Подписку можно загрузить вручную по HTTPS с проверкой сертификата, ограничением размера, времени и перенаправлений. Импорт берёт записи из `proxies:` напрямую, без преобразования в URI. Настройки приложения определяют TUN, DNS, правила, интерфейсы и логирование. Остальные верхнеуровневые поля подписки не передаются ядру.
- `vless://` преобразуется в `type: vless` с сохранением полей Reality и `flow: xtls-rprx-vision`. Для профиля с X25519MLKEM768 формируется `reality-opts.support-x25519mlkem768: true`. `hysteria2://` преобразуется в `type: hysteria2` с `obfs: salamander` и `obfs-password`, когда они заданы. [Reality](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/adapter/outbound/reality.go#L12), [тест X25519MLKEM768 и Vision](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/listener/inbound/vless_test.go#L374), [Hysteria2](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/adapter/outbound/hysteria2.go#L146)
- `mieru://` декодируется в `type: mieru` с сервером, портом или диапазоном, транспортом и учётными данными. Формат ссылки и обязательные поля сверяются с экспортом upstream Mieru, закреплённым в зависимости v3.39.0. В Mihomo подтверждён парсер записи `type: mieru`. Импорт URI остаётся задачей приложения. [Версия зависимости](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/go.mod#L10), [поля Mieru](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/adapter/outbound/mieru.go#L30)
- Декодировать поля ровно один раз, проверять обязательные сочетания до переключения и собирать YAML структурированным сериализатором. Ошибка отдельной записи не должна удалять остальные допустимые профили. Для смешанных списков сохранить порядок и распознавание TrustTunnel, FreeTurn и WireGuard.

### 2. Android TUN, DNS и жизненный цикл

Сервис передаёт Go-мосту FD, YAML с DNS-настройками и интерфейс обратного вызова защиты сокетов. В сгенерированных Java-привязках Go `int` представлен типом `long`. Android передаёт FD как `Long` и преобразует его к `Int` перед вызовом `VpnService.protect`. `VpnService.Builder` задаёт адреса, MTU, маршруты и DNS Android. Производный YAML включает `tun.enable: true`, `stack: gvisor` по умолчанию или `system` после проверки, `auto-route: false`, `auto-redirect: false` и `file-descriptor` от Android. Согласовать DNS-адреса Android с обработкой запросов в ядре и проверить IPv4 и IPv6 для объявленных маршрутов. Собирать стек gVisor с подтверждёнными upstream-тегами. [Разбор TUN](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/config/config.go#L1740), [передача FD](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/listener/sing_tun/server.go#L424), [сборка gVisor](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/.github/workflows/build.yml#L245)

Зафиксировать единственного владельца дескриптора на каждом шаге. Android владеет исходным `ParcelFileDescriptor`, мост получает отдельный дубликат по явному контракту передачи владения. Проверить, когда ядро принимает и закрывает дубликат, включая отказ запуска. Обработка остановки, отзыва разрешения, отмены и частичного старта должна дождаться подтверждения закрытия ресурсов до следующего запуска. Статус «Подключено» требует подтверждения старта TUN. `executor.ApplyConfig()` не возвращает ошибку, а `ReCreateTun()` пишет ошибку в журнал. Нужен проверяемый сигнал готовности от адаптера к закреплённой версии ядра, а не наблюдение за логом. [ApplyConfig](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/hub/executor/executor.go#L83), [ReCreateTun](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/listener/listener.go#L498), [Close](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/listener/sing_tun/server.go#L677)

До создания исходящих сокетов мост устанавливает `dialer.DefaultSocketHook`. В пределах `syscall.RawConn.Control` callback передаёт FD в `protectSocket(fd)`, который вызывает `VpnService.protect(fd)`. Если защита недоступна, вернула `false` или завершилась ошибкой, операция с сокетом отклоняется. Проверить реальные пути TCP, UDP/QUIC, Mieru и DNS, включая bootstrap-резолвинг. Если путь обходит общий dialer, направить его через защищённый dialer либо заблокировать этот путь до устранения обхода. Установка и снятие глобального hook сериализуются с запуском и завершением ядра. Снимать hook можно только после остановки сетевых операций. [SocketControl](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/component/dialer/socket_hook.go#L8), [пути dialer](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/component/dialer/dialer.go#L103)

### 3. Сборка и изоляция Android AAR

Будущий workflow `.github/workflows/build-mihomo.yml` собирает тонкий Go-мост с `gomobile bind -javapkg=com.onetapvpn.mihomo` и выдаёт AAR с версией, списком ABI и контрольной суммой. Пакеты моста и runtime Go проверяются отдельно. Если runtime сохраняет `go.Seq` или конфликтующее имя нативной библиотеки, переименовать runtime-классы, связанный JNI и имя библиотеки согласованно на этапе генерации либо перепаковки. Простого изменения пути класса в ZIP недостаточно. Workflow использует Go 1.26.11, NDK r28c (28.2.13676358) и публичный модуль `golang.org/x/mobile` версии `v0.0.0-20261202152028-1141fba19917` (лицензия BSD-3-Clause). Инструмент собирает привязки для `arm64-v8a`, `armeabi-v7a` и `x86_64` с Android API 24. Исходники генератора изолируются в рабочей копии до сборки Java и JNI. Workflow публикует AAR и SHA-256. [Лицензия x/mobile](https://go.googlesource.com/mobile/+/1141fba19917/LICENSE) Android-сборка должна проверять дубли классов, JNI-сопоставление и загрузку обоих AAR в одном процессе на общих ABI.

### 4. Безопасная диагностика

`MihomoEngine` пишет в Logcat только события из закрытого набора и коды ошибок, например старт, готовность, остановка или отказ защиты сокета. У ядра отключить сырой вывод до разбора конфигурации и удерживать режим `silent`. Полные сообщения исключений, содержимое YAML, URL подписки, UUID, пароль, ключи Reality и пользовательские подписи не пересекают границу журналирования. Проверка TLS остаётся включённой.

## Risks / Trade-offs

- Реальная маршрутизация зависит от покрытия всех исходящих сокетов, включая DNS и UDP. Приёмка требует замеров на Android и проверки отказа callback.
- На совместных ABI сборка и запуск Mihomo и FreeTurn должны проверяться вместе. Успешная компиляция моста сама по себе не подтверждает совместимость JNI.
- При обновлении зависимостей нужно повторить контрактные проверки TUN, защиты и лицензирования. Проверка загрузки AAR на устройстве относится к интеграции с приложением.
