# Замена Xray/sing-box на Mihomo

## Why

Сейчас `LinkParser` распознаёт часть прокси-ссылок, но `XraySingboxEngine` остаётся заглушкой, а диспетчер отклоняет запуск. Mihomo даст этим профилям рабочий Android VPN и позволит напрямую импортировать списки прокси в формате Clash/Mihomo YAML.

## What Changes

- Подключить `MihomoEngine` для VLESS с Reality, включая X25519MLKEM768 и `xtls-rprx-vision`, Hysteria2 с `obfs: salamander` и Mieru.
- Принимать отдельные `vless://`, `hysteria2://`, `mieru://` и подписки Clash/Mihomo YAML с `proxies:`. Схемы без реализации должны получать понятный статус при импорте.
- Передавать Android TUN и настройки DNS в Go-мост. Android управляет маршрутами, а исходящие сокеты ядра проходят через `VpnService.protect(fd)` до использования.
- Собирать `app/libs/mihomo.aar` из открытых исходников в GitHub Actions. Проверять совместную упаковку и загрузку с `freeturn.aar`, включая Java и JNI.
- Оставить в Logcat только безопасные события жизненного цикла с тегом `MihomoEngine`. Сохранить работу TrustTunnel, FreeTurn и существующего WireGuard.

## Capabilities

### New Capabilities

- `mihomo` — импорт профилей, запуск прокси через Android TUN, защита сокетов, изоляция AAR и безопасная диагностика.

### Modified Capabilities

- `vpn-session` — импорт YAML через существующий экран и переходы между Mihomo и остальными VPN-движками через общий жизненный цикл.

## Impact

Реализация затронет `LinkParser`, модели профилей, `EngineDispatcher`, подготовку сессии в `AppVpnService`, Go-мост, подключение AAR в Gradle и будущий workflow `.github/workflows/build-mihomo.yml`. В текущем checkout нет `libbox.aar`. Замена начинается с удаления заглушки и её маршрута, а наличие старого AAR проверяется перед сборкой.
