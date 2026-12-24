# EvoDeck — сервер логов (logsrv)

Независимый приёмник логов: головное устройство шлёт probe-дампы, logcat и
файлы диагностики, сервер складывает их на диск по устройствам.

## Топология

```
ГУ  --HTTPS-->  Cloudflare  -->  Traefik (LXC, 192.0.2.30) :443, TLS
                                   |  http://192.0.2.20:8080
                                   v
                       log (Docker, 192.0.2.20) :8080
```

Traefik нативно в LXC (без Docker), логи — в Docker на другом хосте, поэтому
маршрут задаётся **file-провайдером** Traefik, а не docker-лейблами.

## Эндпоинты

| Метод | Путь | Ключ | Назначение |
|---|---|---|---|
| GET  | `/healthz` | — | проверка живости |
| POST | `/v1/logs` | `X-Api-Key` | загрузка файлов (multipart) |
| GET  | `/v1/logs` | `X-Admin-Key` | список сохранённого |
| GET  | `/v1/logs/download?path=...` | `X-Admin-Key` | скачать файл |
| POST | `/v1/learned?device=…` | `X-Api-Key` | результат «Обучения действиям» одной машины |
| GET  | `/v1/learned/{firmwareId}` | `X-Api-Key` | проверенные привязки прошивки (404 — пока нет) |
| GET  | `/v1/learned` | `X-Admin-Key` | сводка: прошивки, голоса машин, расхождения |
| POST | `/v1/learned/{firmwareId}/decide` | `X-Admin-Key` | одобрить или запретить привязку |
| POST | `/v1/sites` | `X-Admin-Key` | создать сайт (машина + HA) |
| POST | `/v1/sites/claim` | `X-Invite-Code` | самостоятельное создание сайта (если задан `LOG_VOICE_INVITE`) |
| GET  | `/v1/sites` | `X-Admin-Key` | список сайтов и токенов |
| POST | `/v1/sites/{id}/rotate` | `X-Admin-Key` | сменить device-токен |
| GET  | `/v1/voice/templates` | — | общие шаблоны команд |
| POST | `/v1/voice/command` | `X-Ha-Token` | HA: команда + ожидание результата |
| GET  | `/v1/voice/poll?site=...` | `X-Device-Token` | машина: забрать команду |
| POST | `/v1/voice/result` | `X-Device-Token` | машина: результат |
| GET  | `/v1/voice/state?site=...` | `X-Ha-Token` | последние состояния |

### Обучение действиям

Машина присылает файл привязок (формат — `docs/FIRMWARE-COMPAT.md`). Привязка раздаётся остальным машинам той же
прошивки, когда её одинаково проверили `LOG_LEARNED_MIN_DEVICES` машин (по умолчанию 2) или одобрил администратор.
Машины назвали разные номера — `conflict`, не раздаётся до решения. `custom.*` не раздаются. Данные —
`LOG_LEARNED_DIR/<firmwareId>/`. Команд машине этот путь не передаёт.

```bash
curl -s https://logs.example.com/v1/learned -H "X-Admin-Key: <LOG_ADMIN_KEY>"
curl -s -X POST https://logs.example.com/v1/learned/<firmwareId>/decide \
  -H "X-Admin-Key: <LOG_ADMIN_KEY>" -H "Content-Type: application/json" \
  -d '{"action":"light.rear_fog","approve":true,"id":"0x21400451"}'
# запретить: {"action":"light.rear_fog","approve":false}
```

### Голосовой мост (multi-tenant)

Один «сайт» = одна машина + один Home Assistant. У каждого сайта `device_token` (в EvoDeck) и `ha_token` (в HA). Очередь и результаты лежат в
`LOG_VOICE_DIR` (по умолчанию `/data/voice`), раздельно по `site_id`.

Создать сайт (в контейнере или на хосте с Python):

```bash
cd logsrv
docker compose exec log python voiceadmin.py create --name "Мой HA" --device "VIN"
docker compose exec log python voiceadmin.py list
docker compose exec log python voiceadmin.py rotate site_ab12cd34 --field both
docker compose exec log python voiceadmin.py enabled site_ab12cd34 --value off
docker compose exec log python voiceadmin.py secrets site_ab12cd34 --url https://log.example.ru
```

Если запускаете сервер без Docker — те же команды без `docker compose exec log`.

Для публичного сервера можно включить самостоятельное создание сайта по
инвайту: задать `LOG_VOICE_INVITE` и вызывать `POST /v1/sites/claim` с
заголовком `X-Invite-Code`. Инвайт — общий код онбординга, не per-user секрет;
при утечке смените его. Лимит создания сайтов с одного IP — `LOG_VOICE_CLAIM_PER_HOUR`
(по умолчанию 5).

Сервер не выполняет shell: он принимает только `command` из шаблона
(`car.windows.close_all`, `car.sunroof.open`, ...). Дополнительные шаблоны машин
можно положить в `LOG_VOICE_DIR/templates.json` (формат — как `TEMPLATES` в
`app/voice.py`, пример — `templates.example.json`), без пересборки сервера. EvoDeck повторно проверяет
этот же белый список локально. Открытие окон/люка требует `"confirm": true`;
HA-шаблон: `integrations/homeassistant/evodeck_voice.yaml`.

`POST /v1/logs` — multipart: `device`, `kind` (`probe`/`logcat`/`diag`), `note`,
один/несколько `files`. Ложится в `data/logs/<device>/<kind>/<UTC>-<имя>` (имя уже
занято в ту же секунду — `<UTC>-<n>-<имя>`, без перезаписи). Ключ `/v1/logs` и
`/v1/app/publish` проверяется до приёма тела; при 413 запрос не сохраняется частично.

Проверка без Docker (временный каталог, прод-данные не трогает):

```bash
cd logsrv
python tests/voice_smoke.py
python tests/logsrv_regress.py
```

## 1. Хост логов 192.0.2.20 (Docker)

```bash
cd logsrv
cp .env.example .env         # LOG_API_KEY, LOG_ADMIN_KEY, LOG_BACKEND_PORT
docker compose up -d --build
# локальная проверка на самом хосте:
curl -s http://127.0.0.1:8080/healthz
```

`LOG_BACKEND_PORT` (8080) публикуется в LAN — наружу (в интернет) НЕ выставляй,
к нему ходит только Traefik с .16. Защита приёма — `X-Api-Key`.

## 2. Хост Traefik 192.0.2.30 (LXC)

1. Скопировать `traefik/evologs.yml` в каталог file-провайдера Traefik
   (см. `providers.file.directory` в его `traefik.yml`, напр. `/etc/traefik/dynamic/`).
2. Маршрут идёт на штатный HTTPS-entrypoint Traefik `websecure` (:443) — он почти
   наверняка у тебя уже есть, отдельный entrypoint/порт не нужен.
3. Сертификат: если Cloudflare Origin загружен в Traefik как дефолтный — хватит
   `tls: {}`. Если через DNS-01 resolver — раскомментировать `certResolver` в evologs.yml.
4. Traefik с `watch: true` подхватит файл сам; иначе перезапустить.

## 3. Cloudflare / DNS

- `logs.example.com` → публичный IP/NAT хоста Traefik (`192.0.2.30`).
- Порт 443 — стандартный, Cloudflare проксирует без ограничений (оранжевое облако ок).

## Проверка снаружи

```bash
curl -s https://logs.example.com/healthz
echo '{"demo":1}' > probe.json
curl -s -X POST https://logs.example.com/v1/logs \
  -H "X-Api-Key: <LOG_API_KEY>" \
  -F device=TESTVIN -F kind=probe -F files=@probe.json
curl -s https://logs.example.com/v1/logs -H "X-Admin-Key: <LOG_ADMIN_KEY>"
```

## Данные

Логи — в `./data/logs/` на .36 (том). Бэкап — копией папки.

> `docker-compose.prod.yml` (docker-лейблы) — только если держать логи на ОДНОМ
> хосте с Traefik. У тебя хосты разные, используется связка выше. `Caddyfile` не нужен.
