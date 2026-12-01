# Идентичность подписки Remnawave и отсев чужих устройств

Исследование для тикета #59 (карта #56). Версии источников: Remnawave backend 3.4.11 (релиз 2026-11-14, исходники ветки `main` на момент чтения), subscription-page 8.0.1 (тег), docs.rw / remna.st (страница HWID device limit, без номера версии; в тексте ссылки на Panel v2.7.5 и v3.0.0). Всё, что не проверено по коду, помечено «не проверено».

## Коротко

1. Клиент знает **shortUuid** (последний сегмент URL) и ответ подписки. Имя пользователя в ответе есть всегда (`content-disposition: attachment; filename=<username>`), числовой id и UUID — только если оператор сам добавил их шаблонным заголовком.
2. Backend с read-only API-токеном может найти пользователя по shortUuid (`POST /api/users/resolve`) и получить его HWID-устройства (`GET /api/hwid/devices/{id}`).
3. SHA-256(shortUuid) сопоставляется **без перебора**: backend выгружает список пользователей, считает хэши и держит таблицу «хэш → пользователь». Перебор не нужен и всё равно нереален (96 бит энтропии по умолчанию).
4. HWID-устройство регистрируется при запросе подписки с заголовком `x-hwid` и **задаётся клиентом**. Проверка «hwid есть в списке пользователя» отсекает случайный мусор, но не защищает от того, кто знает shortUuid.
5. Рекомендация: слать `sha256("crown-telemetry:" + shortUuid)` и `hwid`; на backend проверять пару (хэш известен, hwid в списке устройств этого пользователя).

## 1. Что клиент знает о пользователе

### URL подписки

`SUBSCRIPTION_URL` = `https://<sub-домен>/<shortUuid>` (backend `TemplateEngine`, `src/common/utils/templates/replace-templates-values.ts`; `resolveSubscriptionUrl` в `subscription.service.ts`). shortUuid — единственный «секрет» в URL; по нему любой получает конфиги пользователя, то есть это учётные данные, а не просто идентификатор.

Генерация (`users.service.ts`, `config.schema.ts`): по умолчанию `SHORT_UUID_METHOD=nanoid`, длина `SHORT_UUID_LENGTH=16` (допустимо 16–64), алфавит 64 символа — около 96 бит. Для `custom`-шаблона код требует минимум 64 бита энтропии (`MIN_SHORT_UUID_ENTROPY_BITS`). Оператор при создании через API может задать shortUuid вручную (`dto.shortUuid`); проверку его длины я не смотрела (не проверено), так что слабые значения теоретически возможны.

### Заголовки ответа

Источник: `getUserProfileHeadersInfo` в `subscription.service.ts` (3.4.11).

| Заголовок | Что внутри | Раскрывает пользователя |
|---|---|---|
| `content-disposition` | `attachment; filename=<username>`, ставится всегда | **да, имя пользователя** |
| `subscription-userinfo` | `upload=0; download; total; expire` (только трафик и срок) | нет |
| `subscription-refill-date` | unix-время следующего сброса | нет |
| `profile-title`, `profile-update-interval`, `support-url`, `announce`, `routing`, `profile-web-page-url` | не фиксированы: после миграции `20260717203703` это обычные `customResponseHeaders`, значения оператора | зависит от шаблона |
| `x-hwid-active`, `x-hwid-not-supported`, `x-hwid-max-devices-reached`, `x-hwid-limit` | статус HWID-лимита | нет |

`customResponseHeaders` проходят через шаблонизатор: доступны `{{USERNAME}}`, `{{ID}}`, `{{SHORT_UUID}}`, `{{EMAIL}}`, `{{TELEGRAM_ID}}`, `{{TAG}}`, `{{DESCRIPTION}}`, `{{SUBSCRIPTION_URL}}` и др. Поэтому «что в `profile-title`» решает оператор: по умолчанию там статичный текст, но он может подставить имя. UUID пользователя в заголовках штатно нет.

### Какие идентификаторы вообще существуют

В контракте 3.4.11 (`libs/contract/models/users.schema.ts`) у пользователя: числовой `id` (он же `userId` в HWID-API), `shortUuid`, `username`, а также `vlessUuid`, `trojanPassword`, `ssPassword`. Отдельного «uuid пользователя» нет; `vlessUuid` — это **ключ доступа к прокси**, использовать его как идентификатор в телеметрии нельзя.

### Что читает Crown сейчас

`SubscriptionMetadata.kt` читает `Subscription-UserInfo`, `Profile-Title`, `Profile-Update-Interval`, `Profile-Web-Page-Url`, `Support-Url`, `Announce`; `SubscriptionFetch.kt` — `x-hwid-max-devices-reached` и `x-hwid-limit`. `content-disposition` не читается. `RequestIdentity.kt` шлёт `x-hwid`, `x-device-os`, `x-ver-os`, `x-device-model` **только если** включена настройка `sub_send_hwid`, а её значение по умолчанию `false` (`SettingsRegistry.kt`).

## 2. API Remnawave

Токен: **API-токен** (роль `ROLE.API`), создаётся в панели администратором (`POST /api/tokens`, только с admin JWT; поля `name`, `expiresInDays`, `scopes`). Это JWT HS256, проверяется `RequestAuthService`. Токены с областями (scopes) появились в 2.8.0 по обсуждению [f.docs.rw/t/topic/129](https://f.docs.rw/t/topic/129) (статус «реализовано», 2026-06-20); в 3.4.11 есть `ScopesGuard`. Формат области `resource:slug`, `*` — всё (`libs/contract/constants/scopes/scope.ts`: `buildEndpointScope`).

| Задача | Эндпоинт | Область (по `endpointDetails`) |
|---|---|---|
| shortUuid → id, username | `POST /api/users/resolve` `{shortUuid}` → `{id, username, shortUuid}` | `users:resolve` (read) |
| shortUuid → полный пользователь | `GET /api/users/by-short-uuid/{shortUuid}` | `users:by-short-uuid` (read) |
| все пользователи (для таблицы хэшей) | `GET /api/users` (offset-пагинация; в описании предупреждение о тяжёлых фильтрах) | `users:list` (read) |
| устройства пользователя | `GET /api/hwid/devices/{userId}` (`userId` — числовой id), ответ `{total, devices[]}` | `hwid-user-devices:list-by-user` (read) |
| все устройства | `GET /api/hwid/devices` | `hwid-user-devices:list` (read) |

Префикс области (`users`, `hwid-user-devices`) взят из `CONTROLLERS_INFO`; итоговые строки областей я собрала по коду `buildEndpointScope` и не проверяла на живой панели. Для телеметрии достаточно read-областей, записи не нужно. Токен хранится только на backend, в APK его быть не должно. У токена есть срок (`expiresInDays`) — это эксплуатационная деталь (ротация).

Поля устройства (`HwidUserDeviceSchema`): `hwid`, `userId`, `platform`, `osVersion`, `deviceModel`, `userAgent`, `requestIp`, `createdAt`, `updatedAt`. `requestIp` хранится в Remnawave; Crown-backend его не читает и не хранит.

Публичный `GET /api/sub/{shortUuid}/info` без токена возвращает `username`, трафик, срок и `subscriptionUrl` (в контроллере нет guard'ов). Для проверки он не нужен: shortUuid уже известен вызывающему.

## 3. Можно ли сопоставить SHA-256(shortUuid) без перебора

Да. Хэш детерминирован, shortUuid-ы всех пользователей backend получает листингом `GET /api/users`, считает SHA-256 каждого и хранит `хэш → {id, username}`. Это O(N) один раз и инкрементальное обновление (при неизвестном хэше — повторная выгрузка, но не чаще раза в минуту, иначе враг заставит backend бесконечно дёргать панель). Для сотен пользователей это килобайты и доли секунды.

Перебор «от хэша к shortUuid» не нужен и не реален: 64^16 = 2^96 ≈ 8·10^28 вариантов; даже при 10^10 хэшей в секунду на GPU это порядка 10^11 лет на один хэш (моя оценка). Слабое место — только вручную заданные короткие shortUuid и `custom`-шаблоны с малой энтропией. Для таких backend может при загрузке списка предупреждать, если встречается shortUuid короче 16 символов.

Хэш не защищает от повтора: кто увидел хэш, может его переслать. Но чтобы получить валидный хэш с нуля, нужно знать shortUuid. Хэш лучше голого shortUuid тем, что утечка базы телеметрии не отдаёт доступ к подписке.

## 4. HWID-устройства: регистрация и лимиты

Код `checkHwidDeviceLimit` / `checkAndUpsertHwidUserDevice` (3.4.11) и [docs.rw — HWID device limit](https://docs.rw/docs/features/hwid-device-limit):

- Заголовок `x-hwid` обязан соответствовать `^[a-zA-Z0-9=-]{10,64}$`, иначе игнорируется целиком (`extract-hwid-headers.util.ts`). Дополнительно читаются `x-device-os`, `x-ver-os`, `x-device-model`, `user-agent`.
- Устройство записывается **при запросе подписки** (в БД через очередь, с небольшой задержкой). Если проверка лимита включена в настройках подписки (`hwidSettings.enabled`) — через проверку лимита; если выключена — всё равно upsert (ветка `else` в `getSubscriptionByShortUuid`). Значит, без включённого лимита устройства тоже копятся, но только те, чей клиент прислал `x-hwid`.
- Лимит: у пользователя `hwidDeviceLimit`; `0` — без лимита (устройства всё равно пишутся), `null` — берётся `fallbackDeviceLimit` (в сидах 999). При превышении подписка не выдаётся, ответ с `x-hwid-max-devices-reached: true`. Если лимит включён, а `x-hwid` нет — ответ «не найдено» (404 по документации).
- Из документации и поиска: лимит срабатывает только в момент добавления/обновления подписки в клиенте; Remnawave не знает, с какого устройства идёт последующее VPN-соединение (слова мейнтейнера в пересказе, первоисточник не открывала — не проверено).
- Админ может удалять устройства (`/api/hwid/devices/delete`, `delete-all`), список меняется.

### Годится ли это как «устройство принадлежит пользователю»

Только как слабая проверка согласованности:

- hwid **присылает клиент**; любой, кто знает shortUuid, может зарегистрировать произвольный hwid подходящего формата (пока не упёрся в лимит; при `0` или 999 лимита практически нет).
- Поэтому «hwid входит в устройства пользователя» доказывает лишь, что пара (shortUuid, hwid) когда-то приходила на сервер подписки. Для чужого мусора без shortUuid этого достаточно, для утёкшего shortUuid — нет.
- Тайминги: свежедобавленное устройство появляется в API с задержкой, удалённое администратором пропадает, пока клиент ещё шлёт события.
- **Условие для Crown:** `sub_send_hwid` по умолчанию `false`. Если для своей подписки клиент не шлёт `x-hwid`, Remnawave его не зарегистрирует, и проверка по списку устройств никогда не пройдёт (а при включённом лимите подписка просто не загрузится). Карта уже определяет устройство как эффективный HWID своей подписки; значит, для своей подписки отправку `x-hwid` надо включать принудительно.

## 5. Варианты идентичности в конверте события

| Вариант | Плюсы | Риски |
|---|---|---|
| A. shortUuid целиком | проще всего; backend сам делает `resolve` | backend (и любая утечка его БД/логов) получает ключ к подписке; хуже всего по приватности |
| **B. SHA-256 хэш shortUuid (+ hwid)** | не раскрывает секрет; сопоставляется без перебора; подделать без shortUuid нельзя | повтор (replay) при перехвате; backend держит кэш пользователей и токен Remnawave; смена shortUuid (revoke) меняет идентичность |
| C. числовой id пользователя | не секрет, коротко | клиент его не знает без шаблонного заголовка у оператора; id последовательные, подделываются перебором — как доказательство бесполезен |
| D. username из `content-disposition` | уже в каждом ответе | не секрет и угадываем; нестабилен (переименование), за прокси заголовок может пропасть; для проверки бесполезен |
| E. `vlessUuid` | уникален | это ключ доступа к прокси; нельзя |
| F. выданный backend токен устройства | поверх B: после первой успешной проверки backend выдаёт случайный токен, дальше проверка без обращения к панели | состояние на клиенте и backend; больше кода; ротация и потеря токена |

Рекомендуется **B** с доменным разделением: `sha256("crown-telemetry:" + shortUuid)` в hex (такой хэш не совпадёт с обычным SHA-256(shortUuid), который может посчитать третья сторона). Сопроводить `hwid` из `x-hwid`. F — опциональное усиление, если нагрузка на панель или повторы окажутся неприемлемыми.

Имена пользователей в Панели (вопрос из «Not yet specified» карты): backend получает `username` по тому же пути (список/resolve) read-токеном; слать имя в конверт не нужно.

## 6. Фильтрация мусора на backend

Предпосылка карты: адрес, домены и ключи извлекаемы из APK, любой может слать запросы. Слои от дешёвых к дорогим:

1. **Форма:** лимит размера тела, схема, обязательные поля, формат хэша (64 hex) и hwid (`^[a-zA-Z0-9=-]{10,64}$`), версия клиента из известного набора. Отказ единым кодом, без разных ответов (иначе оракул «хэш известен»).
2. **Известный хэш:** есть в таблице «хэш → пользователь». Неизвестный: перезагрузка таблицы не чаще раза в N секунд, иначе отказ. Ограничение частоты на хэш и на источник (IP использовать только в памяти для лимита, не хранить).
3. **hwid входит в устройства пользователя:** через `GET /api/hwid/devices/{id}` с кэшем (TTL минуты). Не нашёлся — не терять событие, а положить в карантин на ~сутки и перепроверить (задержка регистрации); после срока удалить.
4. **Квоты:** событий на устройство в час, число разных hwid на пользователя не больше его `hwidDeviceLimit` (или фактического числа в панели плюс запас), идемпотентность по id события.
5. **Статус пользователя:** отключён/истёк — принимать, но помечать (устройство может быть настоящим).
6. **Разделение хранения:** в агрегаты и Панель попадают только проверенные (слои 2–3); карантин — отдельная таблица с коротким хранением.
7. Подпись запросов ключом из APK как защиту от мусора не считать: ключ извлекаем.

## 7. Что менять в других тикетах

- Для своей подписки принудительно отправлять `x-hwid` (по умолчанию `sub_send_hwid=false`), иначе проверка по списку устройств невозможна.
- Конверт: хэш с доменным префиксом; не слать username, id, vlessUuid.
- Backend: read-only API-токен Remnawave с областями (`users:list`/`users:resolve`, `hwid-user-devices:list-by-user`), ротация, секрет только на сервере; панель должна быть доступна backend по сети.
- Если у оператора `hwidSettings.enabled=false` и `hwidDeviceLimit=0`, устройства всё равно пишутся (проверка работает), но защищает минимально.

## Источники

- remnawave/backend 3.4.11: `src/modules/subscription/subscription.service.ts`, `src/modules/subscription/interfaces/subscription-headers.interface.ts`, `src/modules/subscription/utils/get-user-info.headers.ts`, `src/common/utils/templates/replace-templates-values.ts`, `src/common/utils/extract-hwid-headers/extract-hwid-headers.util.ts`, `src/common/request-auth/request-auth.service.ts`, `src/modules/users/users.service.ts`, `src/common/config/app-config/config.schema.ts`, `src/common/utils/short-uuid/*`.
- remnawave/backend 3.4.11, контракт API: `libs/contract/commands/users/resolve-user.command.ts`, `.../users/get-by/get-user-by-short-uuid.command.ts`, `.../users/get-users.command.ts`, `.../hwid/get-user-hwid-devices.command.ts`, `.../hwid/create-user-hwid-device.command.ts`, `.../api-tokens/create.command.ts`, `libs/contract/models/{users,hwid-user-device,subscription-info}.schema.ts`, `libs/contract/constants/scopes/scope.ts`, `libs/contract/api/controllers/{users,hwid,subscription}.ts`, `libs/contract/api/controllers-info.ts`.
- [docs.rw — HWID device limit](https://docs.rw/docs/features/hwid-device-limit) (зеркало remna.st/docs/features/hwid-device-limit).
- [f.docs.rw — Scoped API tokens and presets](https://f.docs.rw/t/topic/129) (форум, не официальная документация).
- Crown: `app/src/main/java/io/nekohasekai/sagernet/group/{RequestIdentity,DeviceDetails,SubscriptionFetch,SubscriptionMetadata}.kt`, `database/SettingsRegistry.kt`.
- Не проверялось на живой панели: точные строки областей токена, валидация вручную заданного shortUuid, поведение за обратным прокси (может резать заголовки), код subscription-page 8.0.1 (смотрела только тег).
