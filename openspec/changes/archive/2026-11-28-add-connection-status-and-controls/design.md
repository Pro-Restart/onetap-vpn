# Проектирование состояния и управления VPN

## Контекст

Контроллер уже сериализует команды и публикует состояние владельца сервиса. Возврат `connect()` пока может сам выставить Connected. Экран хранит состояние импорта, подпись запуска и профиль для запроса согласия в экземпляре Activity. FreeTurn уже сообщает готовность после потока и handshake, но при потере потока сразу завершает попытку. Дельты обновляют нормативные сценарии; описательные разделы базовых спек о старом поведении потребуется сверить при синхронизации. [SessionController.kt:18–51,173–208](../../../../app/src/main/java/com/onetapvpn/engine/SessionController.kt#L18-L208), [MainActivity.kt:31–59,123–190](../../../../app/src/main/java/com/onetapvpn/ui/MainActivity.kt#L31-L190), [FreeTurnEngine.kt:91–137](../../../../app/src/main/java/com/onetapvpn/engine/FreeTurnEngine.kt#L91-L137).

## Решения

### Общий источник и команды

Контроллер публикует доступный в пределах процесса read-only `StateFlow`: Idle, Connecting, WaitingForNetwork, Connected, Reconnecting, Disconnecting, Error с типизированной причиной. Снимок содержит ID попытки и безопасное имя. Экран подписывается с учётом жизненного цикла, сервис строит текст своего уведомления из того же снимка. Ошибка отклонённого переключения не меняет состояние прежней попытки и доступна на экране. Причины отображаются понятными сообщениями без сырого текста SDK. Для TrustTunnel и FreeTurn Connected выставляется по подтверждению готовности от адаптера. Существующие контракты остальных движков сохраняются.

Экран показывает «Отключить» при Connecting, WaitingForNetwork, Connected и Reconnecting. Уведомление содержит то же действие с явным immutable PendingIntent, идентификатор которого уникален для попытки. Обе команды идут в существующий идемпотентный путь остановки. Контроллер отбрасывает устаревшие действия и события, не подтверждает освобождение по одному изменению отображаемого состояния и сохраняет экранную ошибку после снятия уведомления.

### TrustTunnel

Проверен `sources.jar` закреплённого Android SDK 1.3.0. [VpnState.kt:3–9](https://github.com/TrustTunnel/TrustTunnelClient/blob/v1.3.0/platform/android/lib/src/main/java/com/adguard/trusttunnel/VpnState.kt#L3-L9).

| Код SDK | Состояние OneTap |
| --- | --- |
| `CONNECTING (1)` | Connecting до первой готовности, Reconnecting после потери готовности. |
| `CONNECTED (2)` | Connected после наблюдаемого перехода актуального запуска или восстановления. |
| `WAITING_RECOVERY (3)`, `RECOVERING (4)` | Reconnecting. |
| `WAITING_FOR_NETWORK (5)` | WaitingForNetwork. |
| `DISCONNECTED (0)` | При явной остановке завершение по существующим правилам контроллера. При неожиданном выходе — Error с доступной безопасной причиной либо общей причиной завершения. |

`AppNotifier.onStateChanged(Int)` получает глобальный код. При регистрации SDK повторяет последний код, идентификатора попытки нет. Игнорировать начальный снимок при подтверждении нового запуска, события вне активного наблюдения и неизвестные коды. Требовать наблюдаемую последовательность запуска или восстановления перед Connected и не принимать неоднозначное событие за готовность. Эта эвристика не гарантирует атрибуцию при быстром переключении в 1.3.0. Оставить согласованную legacy-семантику остановки, `fallIntoRecovery=false` при первом запуске и 30 секунд ожидания подтверждения при доступной сети. `onConnectionInfo(String)` не служит типизированной диагностикой. [AppNotifier.kt:3–6](https://github.com/TrustTunnel/TrustTunnelClient/blob/v1.3.0/platform/android/lib/src/main/java/com/adguard/trusttunnel/AppNotifier.kt#L3-L6), [VpnService.kt:124–143](https://github.com/TrustTunnel/TrustTunnelClient/blob/v1.3.0/platform/android/lib/src/main/java/com/adguard/trusttunnel/VpnService.kt#L124-L143), [VpnService.kt:272–296](https://github.com/TrustTunnel/TrustTunnelClient/blob/v1.3.0/platform/android/lib/src/main/java/com/adguard/trusttunnel/VpnService.kt#L272-L296), [VpnService.kt:408–421](https://github.com/TrustTunnel/TrustTunnelClient/blob/v1.3.0/platform/android/lib/src/main/java/com/adguard/trusttunnel/VpnService.kt#L408-L421).

### FreeTurn

Проверен исходный коммит AAR v4.2.1 `11f81346cb398b157975107872aad5d6a4143149`. `GetState()` передаёт фазу и число потоков, `TunnelStats()` даёт `Up` и `HandshakeAgeSec` со значением −1 при отсутствии handshake. `connected` ядра отражает наличие потока. При потере потоков после готовности ядро возвращается в `connecting`; собственный таймер показанной ветки ограничивает первый запуск. `OnCaptcha` сообщает о ручной странице отдельным событием. [mobile/api.go:27–32,89–109](https://github.com/hackdiaz-dev/free-turn-proxy/blob/11f81346cb398b157975107872aad5d6a4143149/mobile/api.go#L27-L109), [session.go:395–421](https://github.com/hackdiaz-dev/free-turn-proxy/blob/11f81346cb398b157975107872aad5d6a4143149/internal/session/session.go#L395-L421), [mobile/tunnel.go:22–49](https://github.com/hackdiaz-dev/free-turn-proxy/blob/11f81346cb398b157975107872aad5d6a4143149/mobile/tunnel.go#L22-L49), [mobile/events.go:21–56](https://github.com/hackdiaz-dev/free-turn-proxy/blob/11f81346cb398b157975107872aad5d6a4143149/mobile/events.go#L21-L56).

| Сигнал | Состояние OneTap |
| --- | --- |
| `connecting`, либо `connected` до подтверждения туннеля | Connecting до первой готовности, Reconnecting после потери готовности при доступной сети. |
| `connected`, рабочий поток, поднятый туннель и подтверждённый handshake | Connected. После потери потока или смены сети требуется актуальный признак handshake, а не старый успешный снимок. |
| Внешняя сеть недоступна | WaitingForNetwork до получения пригодного транспорта. Отдельного SDK-кода для сети нет. |
| `captcha` | После начала попытки сохраняется Connecting либо Reconnecting и ведётся отдельное состояние диалога. При потере сети общий статус WaitingForNetwork, дедлайн капчи продолжает идти. |
| `idle`, `error` | Начальный idle не подтверждает запуск. После старта неожиданный idle или error завершают попытку с безопасной причиной, штатная остановка ждёт подтверждения завершения worker через Binder. |

Передать снимки через существующий приватный worker, объединить их с наблюдением внешней сети без использования собственного VPN как признака транспорта. Для Direct допустима рабочая локальная сеть без подтверждённого выхода в интернет. После смены сети отличать старый handshake по снимку возраста и монотонному времени; при недостатке данных сохранять Reconnecting до свежего подтверждения или истечения срока. Наблюдение действует только для текущей попытки, прекращается при остановке и не запускает второй TUN. Сохранить отдельный дедлайн и отмену ручной капчи и действующие условия доступа к Relay. [FreeTurnWorkerService.kt:47–90](../../../../app/src/main/java/com/onetapvpn/engine/FreeTurnWorkerService.kt#L47-L90), [AndroidFreeTurn.kt:129–196](../../../../app/src/main/java/com/onetapvpn/engine/AndroidFreeTurn.kt#L129-L196).

### Сроки, разрешения и хранение

- Ожидание внешней сети и восстановление используют общий бюджет до 2 минут на непрерывный период потери готовности, по монотонным часам. Повторы и смена фаз ожидания не продлевают его. После истечения срока публикуется типизированная ошибка и начинается очистка. Изначальный срок запуска и дедлайн ручной проверки остаются независимыми.
- TrustTunnel 1.3.0 использует ID `1`, текущий OneTap — `2` для основного уведомления и `3` для капчи. Зарезервировать постоянный ID `1001` для основного уведомления. Запрашивать `POST_NOTIFICATIONS` на Android 13+ в контексте подключения. При отказе не блокировать VPN и управление на экране. Вызов startForeground остаётся обязательным; Android может показать службу только в диспетчере активных приложений. [VpnService.kt:45–49,207–214](https://github.com/TrustTunnel/TrustTunnelClient/blob/v1.3.0/platform/android/lib/src/main/java/com/adguard/trusttunnel/VpnService.kt#L45-L49), [AppVpnService.kt:30–34](../../../../app/src/main/java/com/onetapvpn/engine/AppVpnService.kt#L30-L34), [Разрешение Android](https://developer.android.com/develop/ui/views/notifications/notification-permission).
- Импорт, выбор и ожидающий разрешения профиль хранить в ViewModel в памяти. Ожидающий запрос одноразовый и относится к выбранному для него профилю. Bundle, SavedStateHandle, журналы и уведомления не содержат исходный профиль. После смерти процесса OneTap не восстанавливает VPN и игнорирует результат старого запроса. Будущее персистентное хранение профиля требует шифрования с ключом Android Keystore.
- TrustTunnel 1.3.0 записывает TOML в обычные SharedPreferences внутри `start()` без публичного выключателя. Штатный `stop()` очищает запись, а публичный `VpnConfigStorage.clear()` использован дополнительно в `finally` после запроса старта и после остановки. Явный старт передаёт TOML в Intent SDK, поэтому хранилище для него не требуется. OneTap не восстанавливает сессии, его сервис возвращает `START_NOT_STICKY`. Для службы приложения и TrustTunnel отключён Always-on на версиях Android, поддерживающих эту метаданную. Файл настроек SDK исключён из облачного бэкапа и переноса. Решение сохраняет SDK 1.3.0 и рабочий запуск. Кратковременная незашифрованная запись SDK и риск остатка при аварийном завершении до очистки остаются. Очистка через `apply()` асинхронна для диска и не гарантирует отсутствие такой записи. [VpnService.kt:58–82](https://github.com/TrustTunnel/TrustTunnelClient/blob/v1.3.0/platform/android/lib/src/main/java/com/adguard/trusttunnel/VpnService.kt#L58-L82), [VpnService.kt:216–241](https://github.com/TrustTunnel/TrustTunnelClient/blob/v1.3.0/platform/android/lib/src/main/java/com/adguard/trusttunnel/VpnService.kt#L216-L241), [VpnConfigStorage.kt:14–34](https://github.com/TrustTunnel/TrustTunnelClient/blob/v1.3.0/platform/android/lib/src/main/java/com/adguard/trusttunnel/VpnConfigStorage.kt#L14-L34).
- Лимит импорта — 1 МиБ фактических байтов, включая BOM. На IO читать порциями до лимита и одного контрольного байта и закрывать поток. Разбор также увести с UI-потока. При отмене и выборе второго файла не публиковать устаревший результат. При ошибке размера показать «Размер файла превышает 1 МиБ» и сохранить прежний список.

## Проверки

JVM-проверки используют поддельные адаптеры, сеть, часы и потоки. Проверка Android на устройстве подтверждает системные разрешения, повторное создание Activity, независимые уведомления, смену сети, ручную капчу и отсутствие восстановления или незашифрованной записи профиля.
