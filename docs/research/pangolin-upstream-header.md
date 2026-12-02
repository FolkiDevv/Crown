# Pangolin: секретный заголовок к upstream и `Remote-*` после SSO

Исследование для тикета «Проверка Pangolin: секретный заголовок к upstream» (FolkiDevv/Crown#78, карта #56). Опирается на решение «Архитектура backend, хранение и развёртывание» (#72): Pangolin → Newt → Traefik Dokploy → listener Панели.

Версии источников (всё прочитано по коду на этих ревизиях):

| Компонент | Тег | Коммит |
|---|---|---|
| Pangolin (`fosrl/pangolin`) | 1.27.2 | `1a4296fc2b3681a168f2f96a5774ada2c220951f` |
| Pangolin, для сверки с нижней границей | 1.22.0 | файлы по тегу |
| Badger (`fosrl/badger`, плагин Traefik) | v1.8.0 | `2b781d2aec699fe142284ea5c75603bbdc2f0a6d` |
| Newt (`fosrl/newt`) | 1.20.1 | `745110e75fefd6139ada2895818d9a3529c8e33d` |
| Traefik (`traefik/traefik`), версия из установщика Pangolin (`install/config/docker-compose.yml:53`) | v3.7.20 | файл по тегу |
| Документация (`fosrl/docs`) | `main` | `e969fca99955bf103cd1b5bffba65b55ab3c95f8` |

## Коротко

1. **Умеет.** У HTTP-ресурса Pangolin есть «Custom Request Headers» (вкладка HTTP ресурса). Pangolin превращает их в middleware Traefik `headers.customRequestHeaders` на своём Traefik (на VPS), после Badger. Поле есть с 1.10.0, так что нижняя граница 1.22.0 подходит.
2. **Подделать снаружи нельзя.** Traefik делает `Header.Set`: значение клиента с тем же именем заменяется, в любом регистре.
3. **Через Newt доходит без изменений.** Для публичного ресурса Newt — сырой TCP-прокси (`io.Copy`), HTTP он не разбирает. Traefik Dokploy тоже передаёт заголовок дальше.
4. **Клиенту не уходит.** Это заголовок запроса; в ответ он попадает, только если backend сам его вернёт.
5. **`Remote-*` после SSO:** `Remote-User-Id`, `Remote-User`, `Remote-Email`, `Remote-Name`, `Remote-Role`. Пустые поля не ставятся. Badger удаляет такие заголовки клиента до проверки. Документация перечисляет четыре, код ставит пять (подробно ниже).
6. Живая проверка на локальном стенде: Traefik v3.7.20 с тем же middleware → сырой TCP-relay (вместо Newt) → второй Traefik (вместо Dokploy) → `whoami`. Подтверждены пункты 2–4 и то, что прямой путь в Traefik Dokploy пропускает поддельный `Remote-Email`. Сам Pangolin с Badger и Newt не поднимался: их поведение взято из кода.

## 1. Настройка заголовка у ресурса

- Хранение: колонка `resources.requestHeaders` (JSON-массив `{name, value}`), рядом `responseHeaders` — `server/db/pg/schema/schema.ts:197-198`.
- API: `requestHeaders` и устаревший синоним `headers` — `server/routers/resource/updateResource.ts:128-139`. Проверки (`updateResource.ts:204-245`): имя — символы HTTP-токена; значение — печатный ASCII и табуляция; шаблоны `{{…}}` запрещены. Секрет должен быть печатным ASCII, например base64url.
- UI: подпись «Custom Request Headers» («Request headers sent to the downstream targets. One per line: Header-Name: value») — `messages/en-US.json:2503-2504`, форма `src/app/[orgId]/settings/resources/public/[niceId]/http/page.tsx:420`.
- Blueprints тоже умеют: `request-headers[0].name/value` (docs `content/docs/manage/blueprints.mdx:608-618`).
- История: колонка `headers` добавлена в 1.10.0 (`server/setup/scriptsPg/1.10.0.ts:50`), переименована в `requestHeaders` в 1.24.0 (`server/setup/scriptsPg/1.24.0.ts:13`). В 1.22.0 тот же механизм через `resource.headers` (`server/lib/traefik/getTraefikConfig.ts:406-418` и `headersMiddleware.ts` по тегу 1.22.0).

## 2. Как заголовок идёт до контейнера

### Traefik Pangolin (VPS)

- `buildCustomHeadersMiddleware` собирает `headers.customRequestHeaders` из `requestHeaders` (и `Host` из `setHostHeader`) — `server/lib/traefik/headersMiddleware.ts:27-78`, запрос — строки 41-51.
- Порядок middleware роутера ресурса: сначала `badger`, затем `additional_middlewares` из конфига, перезапись пути, потом `<key>-headers-middleware` — `server/lib/traefik/getTraefikConfig.ts:511-544`, роутер `:571-579`. Заголовок ставится только запросу, прошедшему проверку Badger. Badger отправляет в Pangolin заголовки клиента ещё до этого middleware, поэтому в журнал запросов Pangolin секрет не попадает.
- Traefik: `modifyCustomRequestHeaders` — `req.Header.Set(header, value)` для непустого значения, `Del` для пустого — `pkg/middlewares/headers/header.go:118-138` (v3.7.20). `Set` заменяет все значения клиента с тем же каноническим именем.
- Upstream ресурса с сайтом типа `newt` — `http(s)://<IP сайта в туннеле>:<internalPort>` — `server/lib/traefik/loadBalancer.ts:54-58`.

### Newt (домашний сервер)

- Цель публичного ресурса Newt обслуживает в `ProxyManager.handleTCPProxy`: `net.Dial("tcp", targetAddr)` и два `io.Copy` — `proxy/manager.go:617-690`. HTTP не разбирается, заголовки идут как байты.
- HTTP-прокси Newt (`netstack2/http_handler.go:39-55`), который сам ставит `Remote-*` (`netstack2/client_identity.go:90-110`), работает только для **приватных** HTTP-ресурсов (доступ из клиента Pangolin). К публичному ресурсу Панели он не относится.

### Traefik Dokploy и контейнер

Обычный обратный прокси, заголовки запроса передаёт как есть. Проверено на стенде (раздел 5).

## 3. Уходит ли заголовок клиенту

Нет. `customRequestHeaders` меняет только запрос к upstream; для ответа есть отдельный `customResponseHeaders` (`headersMiddleware.ts:53-76`). На стенде в заголовках ответа секрета нет. Утечь он может только из самого backend: эхо заголовков, страница отладки, запись в `tracing`.

Где секрет ещё хранится открыто: в базе Pangolin, в UI ресурса (для админов организации) и в динамической конфигурации Traefik на VPS. Её Traefik забирает с внутреннего порта Pangolin (`server/routers/internal.ts:26`, `/traefik-config`), и её видно в дашборде Traefik, если он включён. Всё это внутри доверенного контура (VPS, админ Pangolin).

## 4. `Remote-*` после входа через SSO

### Что ставит Badger

- Перед установкой Badger удаляет `Remote-User`, `Remote-Email`, `Remote-Name`, `Remote-Role`, `Remote-User-Id`, `Remote-Virtual-Api-Key-Id` из запроса клиента — `badger main.go:323-328`. Затем ставит только поля, которые вернул Pangolin (`Header.Add` при не-nil) — `main.go:378-400`.
- Исключение: при `disableForwardAuth` в конфиге плагина Badger пропускает запрос без проверки и без очистки (`main.go:197-199`). Это глобальный флаг Traefik, по умолчанию выключен.
- Имена по умолчанию — `main.go:43-48`; меняются в конфиге плагина. У Pangolin те же умолчания в `server.remote_headers` — `server/lib/readConfigFile.ts:122-137`.

### Что возвращает Pangolin

- Пользователь Pangolin с доступом к ресурсу (локальный или из OIDC IdP): `userId`, `username`, `email`, `name`, `role` — `server/routers/badger/verifySession.ts:1622-1645`. В заголовках:

| Заголовок | Значение |
|---|---|
| `Remote-User-Id` | id пользователя Pangolin |
| `Remote-User` | username; у пользователя из OIDC это claim по `identifierPath`, **в нижнем регистре** (`server/routers/idp/validateOidcCallback.ts:275-289`) |
| `Remote-Email` | email; у пользователя из OIDC — claim по `emailPath` **без приведения регистра** (`validateOidcCallback.ts:293-300`). Может быть `null`, тогда заголовка нет (`verifySession.ts:113`) |
| `Remote-Name` | имя или нет заголовка |
| `Remote-Role` | все роли пользователя в организации через `", "` |

- Email OTP (белый список): только `Remote-Email` — `verifySession.ts:905-915`, тип `EmailOnlyUserData` `:118-123`.
- PIN, пароль, ссылка без пользователя: заголовков нет.
- Переключатель `forwardIdentityHeaders` у ресурса (по умолчанию `true`, `schema.ts:211-213`). Если он выключен, Pangolin не отдаёт данные пользователя, и Badger ничего не ставит — `verifySession.ts:1225-1237`.

### Где расходится документация

- `content/docs/manage/access-control/forwarded-headers.mdx` перечисляет четыре заголовка и называет `Remote-User` «username or user ID». Код ставит ещё `Remote-User-Id`, а в `Remote-User` всегда username.
- `content/docs/manage/blueprints.mdx:366` и описание поля в API (`updateResource.ts:118`) перечисляют все пять, как в коде.
- По OTP документация совпадает с кодом (только `Remote-Email`).

## 5. Стенд

Docker, порты `127.0.0.1:18380` (Traefik «Pangolin») и `:18381` (Traefik «Dokploy»). Цепочка: Traefik v3.7.20 без Badger, но с тем же middleware `customRequestHeaders: {X-Crown-Panel-Secret: …}`, который генерирует Pangolin → `alpine/socat` TCP-relay (вместо `io.Copy` Newt) → Traefik v3.7.20 (Dokploy) → `traefik/whoami:v1.11.0`.

| Запрос | Что увидел `whoami` | Ответ клиенту |
|---|---|---|
| Через «Pangolin», без заголовка | `X-Crown-Panel-Secret: <секрет>` | секрета нет |
| Через «Pangolin», клиент шлёт `X-Crown-Panel-Secret: forged` и `x-crown-panel-secret: forged2` | одна строка `X-Crown-Panel-Secret: <секрет>` | секрета нет |
| Через «Pangolin», клиент шлёт `X_Crown_Panel_Secret: alias` | `X_crown_panel_secret: alias` отдельным заголовком | — |
| Прямо в «Dokploy» с `Remote-Email: op@example.com` | `Remote-Email: op@example.com`, секрета нет | — |

Последняя строка — та угроза из локальной сети, ради которой нужен секрет. Строка с `_` показывает, что Traefik не склеивает `_` и `-` (см. комментарий в `header.go:119-120`). Backend на hyper/axum их тоже не склеивает, так что ему достаточно читать точные имена.

## 6. Что это значит для listener Панели

- Требовать точный заголовок (например `X-Crown-Panel-Secret`) и сравнивать за постоянное время. Секрет — случайные ≥ 32 байта в base64url, файлом, как остальные секреты backend.
- Затем `Remote-Email` из списка операторов, сравнение **без учёта регистра** (OIDC не приводит email). Нет `Remote-Email` — отказ.
- У ресурса Панели не выключать «Forward Identity Headers».
- Не писать заголовки запроса в `tracing` и не отдавать их эхом.
- Hop Newt → Traefik Dokploy держать внутри хоста (Docker-сеть или loopback) или по HTTPS: иначе секрет идёт открытым текстом по локальной сети, от которой он и защищает.
- Смена секрета: новое значение в Pangolin и в файле backend. На короткое окно запросы будут отклоняться; при желании backend может принимать два значения на время смены.

## Проверить при развёртывании

На своём экземпляре (не нужно для решения, только подтверждение):

1. У ресурса Панели в Pangolin → вкладка HTTP → Custom Request Headers: `X-Crown-Panel-Secret: <значение>`.
2. Временно направить ресурс на `traefik/whoami` в стеке Dokploy; войти через SSO и открыть страницу.
3. В ответе `whoami` должны быть `X-Crown-Panel-Secret` и пять `Remote-*` (без `Remote-Name`, если у пользователя нет имени). Запрос в Traefik Dokploy из локальной сети в обход Pangolin секрета не содержит.
