# Сервер и Telegram для Kyssnet

Откройте [bundle-builder.html](bundle-builder.html) с диска, чтобы зашифровать готовый список ссылок или YAML локально. Для доступа к клиентам 3x-ui запускайте сервер и открывайте страницу через него.

## Запуск

Для сервера нужен Python 3.11 или новее.

```sh
cd /opt/onetapvpn/tools
python3 -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
cp .env.example .env
chmod 600 .env
```

CLI, генератор и бот читают `/opt/otvpn-builder/.env`, а при его отсутствии — `tools/.env` рядом со скриптами. Уже заданные переменные окружения имеют приоритет. Выполнять `source .env` не требуется. В `XUI_BASE_URL` укажите адрес панели вместе с её префиксом, если он задан. В `XUI_PUBLIC_HOST` укажите хост для клиентских URI без схемы и порта. Пароль панели и отдельный `ADMIN_TOKEN` задаются только на сервере. Для HTTPS используется системная проверка сертификатов Python. Частный CA можно добавить в системное доверенное хранилище или указать через `SSL_CERT_FILE`. Для панели с обязательным вторым фактором этот способ входа не подходит.

`EXTRA_LINKS_FILE` можно оставить пустым. Если он задан, положите в него общие ссылки и URL подписок по одному на строку. Относительные пути считаются от каталога `tools/`.

```sh
.venv/bin/python xui_bundle_server.py
```

Откройте `http://127.0.0.1:8643/`, введите токен администратора, найдите пользователя и скачайте файл. API принимает токен в заголовке `Authorization: Bearer …`. Пароль бандла необязателен. Для конфиденциальной передачи используйте отдельный пароль, поскольку общий ключ встроен в приложение.

## Удалённые узлы

Скопируйте [пример конфигурации](remote_nodes.example.json) в `remote_nodes.json`, укажите `REMOTE_NODES_FILE=remote_nodes.json` в `.env` и включите нужные записи через `"enabled": true`. Изменения списка узлов вступают в силу после перезапуска генератора. Если файл не указан, экспорт работает только с панелью и общими ссылками.

На сервере генератора нужен клиент OpenSSH. Укажите ключ `identityFile` и файл `knownHostsFile` с проверенными ключами хостов. Оба пути могут быть относительными к конфигурации узлов. SSH использует ключи и строгую проверку хоста. При `ProtectHome=true` из примера systemd храните файлы в доступном службе каталоге вне домашней директории, например `/etc/onetap-bundle/`.

- **FreeTurn.** На узле должен работать штатный `freeturn` с JSON-RPC proto 3 и доступом к созданию клиентов. Генератор сначала вызывает `client-conf` и создаёт аккаунт через `client-add` только после `not_found`. Для email с `@` и других имён, отклоняемых штатным CLI, используется стабильный псевдоним `xui-<28 hex>`. Оставьте этот префикс генератору. [Допустимые имена](https://github.com/hackdiaz-dev/free-turn-proxy/blob/f254ba7ba83985fd30452254fc314df9b096dac9/scripts/install.sh#L109) · [Команды клиентов](https://github.com/hackdiaz-dev/free-turn-proxy/blob/f254ba7ba83985fd30452254fc314df9b096dac9/scripts/install.sh#L1270-L1295).
- **TrustTunnel.** На узле нужны Linux, Python 3.11+, настроенный endpoint и доступ к каталогу `credentials.toml` для атомарной замены. В `vpn.toml` должен быть подключён этот файл учётных данных. Генератор добавляет отсутствующего пользователя с паролем, `auth` или UUID из панели. Существующая запись сохраняется. `reloadCommand` должен перечитывать учётные данные. Для стандартного endpoint используйте перезапуск службы, поскольку SIGHUP отвечает за настройки TLS и подписки. Команда задаётся массивом аргументов или строкой, разбираемой как аргументы. Для экспорта указываются `vpn.toml`, `hosts.toml` и публичный адрес. [Формат учётных данных](https://github.com/TrustTunnel/TrustTunnel/blob/908ff1a0f2aeee5e73c0437cf3e7abd16e886065/CONFIGURATION.md#L388-L398) · [Аргументы экспорта](https://github.com/TrustTunnel/TrustTunnel/blob/908ff1a0f2aeee5e73c0437cf3e7abd16e886065/endpoint/src/main.rs#L134-L159) · [Поведение SIGHUP](https://github.com/TrustTunnel/TrustTunnel/blob/908ff1a0f2aeee5e73c0437cf3e7abd16e886065/endpoint/src/main.rs#L963-L968).

Активные имена из панели должны состоять из латинских букв, цифр и символов `. _ @ -`. Синхронизация стартует при запуске генератора и повторяется каждые 60 секунд без перекрывающихся фоновых циклов. При сборке генератор сверяет активных клиентов на всех узлах параллельно и ждёт персональные ссылки выбранного пользователя. Если узел не отдал ссылку, API отвечает ошибкой. Отключение пользователя в панели не удаляет ранее созданные аккаунты с узлов.

Для узла FreeTurn можно задать `displayName` как имя локации и `allowDirect: false`, если доступен только «Обход белых». В бандле сначала идут FreeTurn, затем TrustTunnel, профили из 3x-ui по возрастанию `subSortIndex` (или `sortOrder` / `sort`), затем по ID при равном приоритете, и общие ссылки из `EXTRA_LINKS_FILE`. Инбаунды с `excludeFromSub: true` исключаются. [Порядок подписок в 3x-ui](https://github.com/MHSanaei/3x-ui/blob/main/internal/sub/service.go).

## systemd

Пример `/etc/systemd/system/onetap-bundle.service`. Создайте системного пользователя `onetap-bundle` и предоставьте ему чтение `.env` и файла дополнительных ссылок.

```ini
[Unit]
Description=Kyssnet bundle generator
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=onetap-bundle
Group=onetap-bundle
WorkingDirectory=/opt/onetapvpn/tools
ExecStart=/opt/onetapvpn/tools/.venv/bin/python xui_bundle_server.py
Restart=on-failure
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=strict
ProtectHome=true
ReadWritePaths=/opt/otvpn-builder

[Install]
WantedBy=multi-user.target
```

```sh
sudo systemctl daemon-reload
sudo systemctl enable --now onetap-bundle
```

## Telegram-бот

Укажите общий `ACCESS_DB_PATH` для генератора, бота и CLI. По умолчанию это `/opt/otvpn-builder/access.db`. До запуска служб создайте каталог с режимом `0700` и владельцем `onetap-bundle`. При другом пути укажите его родительский каталог в `ReadWritePaths` обеих служб. Сохраните базу при переносе сервера.

Добавьте в `.env` `TG_BOT_TOKEN` и публичный HTTPS-адрес генератора `PUBLIC_SUB_BASE_URL` вместе с префиксом Caddy. Бот обращается к генератору по `BUILDER_API_URL` и использует тот же `ADMIN_TOKEN`. `TG_DEVELOPER_USERNAME` задаёт контакт разработчика, а `TG_ADMIN_IDS` добавляет получателей уведомлений. Права администратора выдаёт только SQLite.

```sh
sudo install -d -m 0700 -o onetap-bundle -g onetap-bundle /opt/otvpn-builder
sudo -u onetap-bundle .venv/bin/python admin_cli.py admin-add @owner_name
```

После `admin-add` администратор открывает личный чат с ботом и отправляет `/start`. При первом входе бот закрепляет запись за числовым Telegram ID. Существующие привязки из старой базы не следует автоматически переводить в права по имени. Создайте проверенные привязки командами `grant`.

CLI без аргументов открывает меню. Эти же действия доступны кнопками администратора в боте.

| Команда | Действие |
|---|---|
| `admin-add @username` / `admin-remove @username` | Добавить или снять администратора |
| `grant @username [client_email]` | Выдать доступ и подготовить удалённые профили |
| `revoke @username` | Отозвать ссылку и удалить учётные данные из 3x-ui, FreeTurn и TrustTunnel |
| `list` | Показать администраторов, привязки и статусы |
| `rename old_client new_client` | Обновить имя в 3x-ui, на удалённых узлах и в SQLite |

Новый клиент добавляется ко всем включённым инбаундам с `excludeFromSub != true`, затем синхронизируется с удалёнными узлами. Для общего клиента на нескольких инбаундах используйте 3x-ui с `POST /panel/api/clients/add`. Если этого API нет, генератор использует `POST /panel/api/inbounds/addClient` для каждого инбаунда. Некоторые старые версии, включая v2.8.11, отклоняют повторный email на другом инбаунде и удаление последнего клиента через прежний API. В таком случае команда сообщает о незавершённой операции. [Актуальный API 3x-ui](https://github.com/MHSanaei/3x-ui/blob/main/internal/web/controller/client.go#L277-L339) · [Ограничения API v2.8.11](https://github.com/MHSanaei/3x-ui/blob/v2.8.11/web/service/inbound.go#L580-L620).

`revoke` блокирует выдачу сразу, затем удаляет клиента из всех инбаундов, вызывает `client-remove` на FreeTurn и атомарно удаляет секцию учётных данных TrustTunnel с перезагрузкой. Запись пользователя физически удаляется из `users`. При частичном сбое отдельный журнал сохраняет задачу на повтор. CLI завершится с ненулевым кодом, а бот перечислит сервисы, где удаление не подтверждено. После повторного `grant` создаётся новая запись, а подписка получает новый URL. Общие профили из `EXTRA_LINKS_FILE` принадлежат отдельным учётным записям. [Удаление в 3x-ui](https://github.com/MHSanaei/3x-ui/blob/main/internal/web/controller/client.go#L342-L417) · [Команда FreeTurn client-remove](https://github.com/hackdiaz-dev/free-turn-proxy/blob/f254ba7ba83985fd30452254fc314df9b096dac9/scripts/install.sh#L1298-L1306).

Для `rename` нужен актуальный API 3x-ui. FreeTurn создаёт новый ключ клиента, а TrustTunnel сохраняет пароль. При сбое повторите ту же команду. Бот выдаёт новый URL после завершения переименования.

Версия библиотеки и её контракт указаны в [описании зависимости](design.md).

Пример `/etc/systemd/system/onetap-bundle-bot.service` использует того же системного пользователя, что и генератор.

```ini
[Unit]
Description=Kyssnet Telegram delivery
After=network-online.target onetap-bundle.service
Wants=network-online.target onetap-bundle.service

[Service]
Type=simple
User=onetap-bundle
Group=onetap-bundle
WorkingDirectory=/opt/onetapvpn/tools
UMask=0077
ExecStart=/opt/onetapvpn/tools/.venv/bin/python tg_bot.py
Restart=on-failure
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=strict
ProtectHome=true
ReadWritePaths=/opt/otvpn-builder

[Install]
WantedBy=multi-user.target
```

```sh
sudo systemctl daemon-reload
sudo systemctl enable --now onetap-bundle-bot
```

## Caddy

Добавьте в HTTPS-сайт Caddy следующие маршруты. Существующий `handle_path` проксирует форму, Mini App, API и подписки, убирая префикс перед передачей Python. Если включён access log, исключите запросы с данными авторизации из него. [Директива Caddy log_skip](https://caddyserver.com/docs/caddyfile/directives/log_skip).

```caddyfile
redir /api_v3/keygen /api_v3/keygen/ 308
@private_vpn path /api_v3/keygen/sub/* /api_v3/keygen/webapp/api/*
log_skip @private_vpn
handle_path /api_v3/keygen/* {
    reverse_proxy 127.0.0.1:8643
}
```

Открывайте `https://<ваш-домен>/api_v3/keygen/`. В показанном режиме Caddy завершает HTTPS, Python слушает только IPv4 loopback.

Для Mini App задайте одинаковые `TG_BOT_TOKEN`, `PUBLIC_SUB_BASE_URL` и `ACCESS_DB_PATH` в службах бота и генератора. `PUBLIC_SUB_BASE_URL` должен включать внешний префикс, например `https://vpn.example.com/api_v3/keygen`. После обновления файлов перезапустите обе службы. В Telegram отправьте боту `/start` и нажмите кнопку Kyssnet или используйте меню бота. Страница открывается по `/api_v3/keygen/webapp/`, запросы идут под `/api_v3/keygen/webapp/api/`.

Кнопка в чате открывает Mini App. Кнопка «🚀 Открыть в Kyssnet» внутри Mini App открывает HTTPS-маршрут open.html через Telegram.WebApp.openLink. Для автоматического открытия в Android опубликуйте [assetlinks.json](assetlinks.json) по /.well-known/assetlinks.json вне префикса генератора. Для домена bridge.geniigg.ru настройте действительный HTTPS на стандартном порту и выдачу файла на 8642. Файл должен возвращаться с типом application/json без перенаправления. Исключите URL open.html из журналов доступа, поскольку query содержит персональную ссылку. [Android App Links](https://developer.android.com/training/app-links/configure-assetlinks).

API проверяет подписанные Telegram данные из заголовка `X-Telegram-Init-Data` и принимает их в течение 24 часов. После истечения срока откройте Mini App снова. Mini App показывает доступ к подписке, а сводка узлов — результат последней синхронизации, если она была. Запрос доступа приходит администраторам в чат с кнопками одобрения и отказа. Учётные данные бота и заголовок авторизации не должны попадать в журналы прокси. [Проверка Telegram initData](https://core.telegram.org/bots/webapps#validating-data-received-via-the-mini-app).

Выберите пользователя в форме и скопируйте «Ссылку подписки (.otvpn)». Ссылка сама даёт доступ к профилям клиента. Передавайте её только клиенту и исключите пути подписок (в примере `/api_v3/keygen/sub/*`) из журналов Caddy и других прокси. Смена `ADMIN_TOKEN` отзывает все ранее выданные ссылки.

Фоновая синхронизация каждые 60 секунд прогревает кэш зашифрованных бандлов в памяти. Ручная сборка также обновляет кэш, а пароль ручной выгрузки применяется только к скачиваемому вручную файлу. `SUBSCRIPTION_CACHE_TTL_SEC` задаёт срок свежести (по умолчанию 300 секунд). При истечении TTL сервер сразу возвращает последнюю копию и обновляет её в фоне. При отсутствии копии запрос ждёт сборку. Отключённый клиент теряет доступ при ближайшем обновлении списка из панели. Если панель недоступна, сервер использует последнее подтверждение доступа до 120 секунд.

## Совместимость и тесты

Экспорт использует локальные поля inbound и настроенный публичный хост. Он не разворачивает правила дополнительных хостов панели. Экспортируются VLESS, включая Reality, XHTTP и gRPC, Hysteria2, Trojan и VMess. Android-клиент Kyssnet импортирует VLESS Reality/gRPC, Hysteria2, Mieru, TrustTunnel и FreeTurn. Trojan, VMess и VLESS XHTTP в этой версии доступны на стороне генератора.

Реализация API сверена с 3x-ui на коммите `ed2edf6`. [Вход и CSRF](https://github.com/MHSanaei/3x-ui/blob/ed2edf65709e27be4d315d9cbbfd52c794f71ae2/internal/web/controller/index.go#L89) · [Список inbound](https://github.com/MHSanaei/3x-ui/blob/ed2edf65709e27be4d315d9cbbfd52c794f71ae2/internal/web/controller/inbound.go#L182) · [Форматы ссылок](https://github.com/MHSanaei/3x-ui/blob/ed2edf65709e27be4d315d9cbbfd52c794f71ae2/internal/sub/service.go#L1344).

```sh
python -m unittest discover -s tools
```
