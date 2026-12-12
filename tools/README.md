# Генератор бандлов .otvpn

Откройте [bundle-builder.html](bundle-builder.html) с диска, чтобы зашифровать готовый список ссылок или YAML локально. Для доступа к клиентам 3x-ui запускайте сервер и открывайте страницу через него.

## Запуск

Для сервера нужен Python 3.10 или новее.

```sh
cd /opt/onetapvpn/tools
python3 -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
cp .env.example .env
chmod 600 .env
```

Заполните `.env` или передайте параметры через окружение. В `XUI_BASE_URL` укажите адрес панели вместе с её префиксом, если он задан. В `XUI_PUBLIC_HOST` укажите хост для клиентских URI без схемы и порта. Пароль панели и отдельный `ADMIN_TOKEN` задаются только на сервере. Для HTTPS используется системная проверка сертификатов Python. Частный CA можно добавить в системное доверенное хранилище или указать через `SSL_CERT_FILE`. Для панели с обязательным вторым фактором этот способ входа не подходит.

`EXTRA_LINKS_FILE` можно оставить пустым. Если он задан, положите в него общие ссылки и URL подписок по одному на строку. Относительные пути считаются от каталога `tools/`.

```sh
.venv/bin/python xui_bundle_server.py
```

Откройте `http://127.0.0.1:8643/`, введите токен администратора, найдите пользователя и скачайте файл. API принимает токен в заголовке `Authorization: Bearer …`. Пароль бандла необязателен. Для конфиденциальной передачи используйте отдельный пароль, поскольку общий ключ встроен в приложение.

## systemd

Пример `/etc/systemd/system/onetap-bundle.service`. Создайте системного пользователя `onetap-bundle` и предоставьте ему чтение `.env` и файла дополнительных ссылок.

```ini
[Unit]
Description=OneTap VPN bundle generator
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

[Install]
WantedBy=multi-user.target
```

```sh
sudo systemctl daemon-reload
sudo systemctl enable --now onetap-bundle
```

## Caddy

Добавьте в HTTPS-сайт Caddy следующие маршруты. Форма и API доступны под одним префиксом, а к Python приходят пути `/` и `/api/*`.

```caddyfile
redir /api_v3/keygen /api_v3/keygen/ 308
handle_path /api_v3/keygen/* {
    reverse_proxy 127.0.0.1:8643
}
```

Открывайте `https://<ваш-домен>/api_v3/keygen/`. В показанном режиме Caddy завершает HTTPS, Python слушает только IPv4 loopback.

## Совместимость и тесты

Экспорт использует локальные поля inbound и настроенный публичный хост. Он не разворачивает правила дополнительных хостов панели. Экспортируются VLESS, Hysteria2, Trojan и VMess. Поддержка конкретной ссылки зависит от импортера. Текущий OneTap VPN пропускает Trojan, VMess и VLESS XHTTP.

Реализация API сверена с 3x-ui на коммите `ed2edf6`. [Вход и CSRF](https://github.com/MHSanaei/3x-ui/blob/ed2edf65709e27be4d315d9cbbfd52c794f71ae2/internal/web/controller/index.go#L89) · [Список inbound](https://github.com/MHSanaei/3x-ui/blob/ed2edf65709e27be4d315d9cbbfd52c794f71ae2/internal/web/controller/inbound.go#L182) · [Форматы ссылок](https://github.com/MHSanaei/3x-ui/blob/ed2edf65709e27be4d315d9cbbfd52c794f71ae2/internal/sub/service.go#L1344).

```sh
python -m unittest discover -s tools
```
