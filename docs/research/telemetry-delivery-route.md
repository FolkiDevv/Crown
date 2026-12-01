# Маршрут отправки телеметрии при включённом VPN

Тикет: FolkiDevv/Crown#61 (карта #56). Все ссылки на код — по `origin/develop` на момент исследования (commit `a79955aa`). Выводы про поведение Android помечены: «доки» (developer.android.com), «AOSP» (исходники, прочитаны) или «не проверено» (нужен эмулятор).

## Короткий ответ

1. Собственный трафик Crown сейчас идёт тремя разными путями, и какой из них — зависит не от режима, а от того, как собран клиент: через **mixed inbound** (SOCKS/HTTP на 127.0.0.1, ядро в `:bg`), через **саму tun** (обычный сокет в приложении, которое охвачено VPN), или **мимо VPN** (приложение не охвачено). В обычных настройках и во всех режимах простого интерфейса это «через ядро по правилам маршрутизации», а не «гарантированно через прокси».
2. Напрямую мимо туннеля отправить можно из обоих процессов и без `allowBypass`: все процессы Crown — один uid, а владелец активного VPN (uid приложения, получившего согласие) в Android «protectable» и может привязывать сокеты к физической сети. Это уже делает код «Починки» и наблюдатель сети. Поэтому `protect()` для телеметрии не нужен, а `allowBypass` включать не надо.
3. Различить «туннель сломан» и «backend недоступен» можно тремя запросами к одному и тому же `GET /health` backend: через туннель, напрямую через физическую сеть, плюс уже существующая проба нейтральных адресов через физическую сеть и URL-тест текущего соединения. Таблица решений — в разделе 4.

## 1. Как идёт трафик Crown сейчас

### 1.1. Что именно определяет путь

`VpnService.openTun` (`app/src/main/java/io/nekohasekai/sagernet/bg/VpnService.kt:169`) строит tun с per-app списками из конфигурации ядра:

- include-режим (`addAllowedApplication`): `VpnService.kt:223-236`. Если ни одно приложение не установлено или `keepSelf` и Crown не в списке, Crown добавляется принудительно (`:230-235`).
- exclude-режим (`addDisallowedApplication`): `VpnService.kt:238-248`. Crown из списка пропускается только при `keepSelf` (`:242`).
- `keepSelf = DataStore.mixedInboundDisabled` (`:221`, `DataStore.kt:172`): Crown принудительно остаётся в tun **только когда mixed inbound выключен** (VPN-режим плюс `disable_mixed_inbound`). Комментарий в `:218-220` объясняет: без mixed inbound запросы приложения рассчитывают на tun.
- `allowBypass`: `VpnService.kt:262` (`DataStore.allowBypass`, `DataStore.kt:99`, по умолчанию `false`, переключатель в `settings_general.xml:60`). В простом интерфейсе его никто не ставит (по `grep` в `app/src/simple` нет упоминаний).
- `setUnderlyingNetworks`: `VpnService.kt:344-351`, сеть берётся из `SagerNet.underlyingNetwork`. Это сеть для апстрима самого VPN, на маршрут запросов приложения не влияет.
- HTTP-прокси VPN (`setHttpProxy`, API 29+): `VpnService.kt:251-259`, только рекомендация и только для приложений в tun.

### 1.2. Как собираются HTTP-клиенты приложения

Все они в `app/src/main/java/io/nekohasekai/sagernet/ktx/Nets.kt`:

- `appRequestsViaProxy()` (`:51`) = `net_use_proxy` или proxy-режим сервиса. В простом интерфейсе `net_use_proxy` намеренно не включается (`openspec/changes/simple-ui-redesign/design.md`, абзац «Подписки через туннель»).
- `newHttpClient` (`:82-118`): при `viaProxy` **и** подключённом сервисе (`DataStore.serviceState.connected`, `:92`) — SOCKS на `127.0.0.1:inboundSocksPort` (`:96`); если mixed inbound выключен — `viaTunnel()` (`:93-94`); иначе (не `viaProxy`) — обычный клиент по умолчанию.
- `httpGet` (`:167`), путь для подписок: то же, но HTTP-прокси (`:183-198`), и при `net_use_proxy` без запущенного профиля — ошибка `subs_request_proxy_no_profile` (`:180-182`), а не прямой запрос.
- `appHttpClient` (`:290-325`) — стриминг (геоданные `XrayGeoAssets.kt:227`, виджет `ExitIp.kt:197-199`).
- `viaTunnel()` (`:70-78`): сокеты и DNS привязаны к сети с `TRANSPORT_VPN` (`tunnelNetwork()`, `:60-64`), а когда её нет — запрос **падает**, а не уходит в обход (`request_tunnel_unavailable`).
- Остальные клиенты: `UpdateChecker.httpClient` (`update/UpdateChecker.kt:76-77`) использует `newHttpClient`; WebDAV (`database/backup/WebDavBackup.kt:84`) — `viaProxy = false`; `SubscriptionFetch.kt:71` — `httpGet`. Ни один из них не выбирает `Network` сам (кроме `viaTunnel` и кода «Починки»), `bindProcessToNetwork` нигде не вызывается (`grep`).

### 1.3. Таблица: куда идёт собственный запрос Crown при включённом VPN (VPN-режим)

Режим «per-app» — настройки `proxyApps`/`bypass`/`individual` (`DataStore.kt:100-102`, `ConfigGenerator.kt:734-736`). Своё приложение в списках классического UI скрыто (`AppManagerActivity.kt:61-64`, `AppListActivity.kt:119`), но стоит в списке, если он пришёл из бэкапа или импорта (`AppManagerActivity.kt` около `:431`).

| Режим | Mixed inbound включён (по умолчанию) | Mixed inbound выключен |
|---|---|---|
| per-app выключен | `viaProxy`: через ядро по правилам, минуя tun (loopback). Не `viaProxy`: обычный сокет, Crown в tun, ядро решает по правилам | Crown в tun; `viaTunnel` или обычный сокет — в tun |
| exclude (классика), Crown не в списке | как выше | как выше |
| exclude, Crown в списке (импорт/бэкап) | `viaProxy`: через ядро. Не `viaProxy`: **мимо VPN** — Crown исключён | `keepSelf` оставляет Crown в tun (`:242`) |
| include (классика), Crown не в списке | `viaProxy`: через ядро. Не `viaProxy`: **мимо VPN** (Crown не охвачен; `keepSelf` ложно) | `keepSelf` добавляет Crown в include (`:233-236`), трафик в tun |
| Простой интерфейс, любой из 4 режимов | `TrafficModePlan.scope` (`simple/modes/TrafficMode.kt:88-100`): Crown всегда внутри (в include добавлен, из exclude убран), `net_use_proxy` выключен ⇒ обычный сокет **в tun**, дальше решает маршрутизация ядра («Белые списки» — через прокси) | то же |
| proxy-режим (`MODE_PROXY`), нет tun | `appRequestsViaProxy()` истинно: через mixed inbound; tun нет, обычный сокет — физическая сеть | недостижимо (`mixedInboundDisabled` только в VPN-режиме) |

Что важно для телеметрии:

- «Через туннель» на деле значит «через ядро по правилам маршрутизации». Домен backend может попасть под правило `direct` (ядро выйдет в физическую сеть защищённым сокетом) или `block`. Для своего backend нужен явный выход (правило или домен в списке своего сервера), иначе путь недетерминирован. Это вопрос к тикетам о клиенте/конфигурации ядра, здесь только фиксируется.
- В «Белых списках» (Auto при обнаруженных белых списках) прямой путь к backend на цензурируемой сети может быть закрыт, а через туннель открыт: поэтому порядок «сначала VPN, затем напрямую» правильный.
- Из `:bg` запросы ведут себя так же, но состояние сервиса там берётся из `DataStore.baseService` (`Nets.kt:284`, `serviceConnected()`), а не из `DataStore.serviceState`, который в `:bg` не обязательно актуален. Для общего кода отправки надо использовать `serviceConnected()`, а не `serviceState` напрямую.

### 1.4. Сокеты ядра и `protect`

Ядро живёт в `:bg` (`SagerNet.kt:88`). Его исходящие сокеты защищает `NativeInterface.autoDetectInterfaceControl(fd)` → `DataStore.vpnService?.protect(fd)` (`moe/matsuri/nb4a/NativeInterface.kt:55-57`; `usePlatformAutoDetectInterfaceControl() = true`, `:52`). `DataStore.vpnService` непусто только в `:bg`. DNS ядра — `LocalResolverImpl` (`moe/matsuri/nb4a/net/LocalResolverImpl.kt:55,69`) по `SagerNet.underlyingNetwork`. Сеть по умолчанию отслеживает `DefaultNetworkListener` (`utils/DefaultNetworkListener.kt:160-187`; для API 31+ `registerBestMatchingNetworkCallback`, 28-30 `requestNetwork` — нужен `CHANGE_NETWORK_STATE`, он в манифесте `AndroidManifest.xml:14`), результат складывается в `SagerNet.underlyingNetwork` в `:bg` (`SagerNet.kt:91-95`, `BaseService.kt:706-725`) и в UI-процессе (`SagerNet.kt:121-125`). В `:watch` (`AndroidManifest.xml:453-456`) такого слушателя нет.

## 2. Можно ли отправить запрос мимо туннеля

### 2.1. Правило Android (AOSP, `netd`)

`NetworkController::checkUserNetworkAccessLocked` (platform/system/netd, `server/NetworkController.cpp`, ветка android14-release) отказывает с `-EPERM`, если выбрана физическая сеть, а на uid действует **secure** VPN и uid **не** в `mProtectableUsers`:

```
if (virtualNetwork && virtualNetwork->isSecure() &&
        mProtectableUsers.find(uid) == mProtectableUsers.end()) return -EPERM;
```

- «Secure» = VPN собран **без** `allowBypass()` (доки `VpnService.Builder.allowBypass`: по умолчанию приложения не могут обойти VPN; с `allowBypass` могут использовать `bindProcessToNetwork` и аналоги, чтобы слать напрямую).
- `mProtectableUsers` пополняется `allowProtect(uid)` для uid владельца VPN в `Vpn.prepareInternal` (android13-release, `Vpn.java`: `mNms.denyProtect(mOwnerUID)` для старого и `mNms.allowProtect(mOwnerUID)` для нового пакета). То есть uid приложения, которому выдано согласие на VPN и которое сейчас владелец, может привязывать сокеты к любой сети **независимо от `allowBypass`**. Это объясняет, почему код «Починки» и наблюдатель в `:bg` работают при выключенном `allowBypass`.
- Все процессы Crown (`main`, `:bg`, `:watch`) — один uid, поэтому право общее для всех.

### 2.2. Что требуется для прямого запроса

| Что | Из UI | Из `:bg` |
|---|---|---|
| Физическая сеть | `SagerNet.underlyingNetwork` (`SagerNet.kt:121-125`) или `activeNetwork` без `TRANSPORT_VPN` (`DeviceRepairChecks.kt:166-171`) | `SagerNet.underlyingNetwork` (`SagerNet.kt:91-95`) |
| HTTP | OkHttp с `.proxy(Proxy.NO_PROXY).socketFactory(network.socketFactory).dns(network::getAllByName)` — готовый образец `NetworkProber.client` (`simple/regime/NetworkProber.kt:156-167`; `.proxy(NO_PROXY)` задан в `:79`) | то же |
| DNS | `Network.getAllByName` (доки: резолв на этой сети), как `FallbackDns.lookup` (`NetworkProber.kt:227-256`) | то же |
| `VpnService.protect()` | не нужен и недоступен (нужен экземпляр сервиса, а он только в `:bg`) | можно (`DataStore.vpnService?.protect(fd)`), но `Network.socketFactory` проще и не требует сервиса |
| Разрешения | `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE` — уже в манифесте (`AndroidManifest.xml:13-14,18`) | то же |
| Согласие на VPN | должно быть и Crown должен быть текущим владельцем VPN | то же |

`bindProcessToNetwork` использовать **не надо**: он привязывает весь процесс, ломает остальной трафик (SOCKS на loopback, `viaTunnel`) и в `:bg` затронул бы ядро. Нужен только точечный `socketFactory`.

### 2.3. Ограничения и подводные камни

1. **Чужое VPN.** Если активно VPN другого приложения, Crown не protectable и получит `EPERM`. В коде это уже учтено: `DeviceRepairChecks.otherVpnActive` (`:278-285`), пропуск `SkipReason.OTHER_VPN` (`:190-192`). Для телеметрии: ошибка привязки = «прямой путь недоступен», не «backend недоступен».
2. **Сеть исчезла.** Сокетная фабрика привязана к `Network`; после её потери «перестаёт работать» (доки `getSocketFactory`). Надо брать сеть непосредственно перед отправкой и различать `NETWORK_GONE` (в коде — `ProbeFailures.isNetworkGone`, `NetworkProber.kt:185`).
3. **Always-on + «Блокировать соединения без VPN» (lockdown).** Привязка к физической сети, возможно, блокируется межсетевым экраном системы. Не проверено (нужен эмулятор с включённым lockdown).
4. **`:watch`.** Слушателя сети нет; телеметрию оттуда лучше не отправлять, а передавать в `:bg` или UI.
5. **Версии Android.** `Network.socketFactory`, `bindSocket(Socket)`, `allowBypass` — API 21; `bindSocket(DatagramSocket)` — API 22; `registerBestMatchingNetworkCallback` — API 31; `setHttpProxy`/`setMetered` — API 29; `excludeRoute` — API 33 (`VpnService.kt:224-247`). Проверка `protectable` в netd на android14-release прочитана; для 15/16 поведение не проверялось.
6. **Приложение не охвачено VPN** (include без Crown, exclude с Crown): прямой путь — обычный запрос по умолчанию; привязка к физической сети тоже допустима (нет secure VPN для uid).
7. **Проверка уже в проде.** «Починка» (UI) и наблюдатель (`:bg`) используют именно этот приём при включённом VPN (`NetworkProber.kt:1-52`, `DeviceRepairChecks.kt:173-201`; `openspec/changes/simple-ui-redesign/design.md` D6 и D8).

### 2.4. Варианты реализации «сначала через VPN, иначе напрямую»

**A. Через ядро (mixed inbound или tun) → иначе прямой клиент `NetworkProber`-типа.**
- Путь VPN: `newHttpClient(viaProxy = true)` (при выключенном mixed inbound — `viaTunnel`). Подходит из UI и `:bg`; использовать `serviceConnected()`.
- Путь прямой: OkHttp с `socketFactory` физической сети; нужно не более 20 строк поверх `NetworkProber.client`, но ему нужен `SimpleConfig` (`NetworkProber.client(network, config)`), которого в основном (classic) варианте нет. Значит общий код надо вынести из `app/src/simple` в `app/src/main` или написать ровно такой клиент рядом с `Nets.kt`.
- Плюс: ни одной новой привилегии. Минус: «через VPN» ≠ «через прокси»; нужен явный маршрут для домена backend.

**B. Только прямой клиент, без VPN.** Проще, но на сетях с белыми списками не дойдёт; не соответствует решению карты («сначала VPN»).

**C. Включить `allowBypass`.** Не нужно (см. 2.1) и меняет модель безопасности для всех приложений (любое приложение сможет обойти VPN). Отклонить.

**D. `protect()` на сокетах телеметрии в `:bg`.** Работает только в `:bg`, не лучше `socketFactory`; отклонить.

## 3. Какие сигналы уже есть

| Сигнал | Где | Что говорит |
|---|---|---|
| Состояние сервиса | `BaseService.data.state` в `:bg`; `DataStore.serviceState` в UI (`DataStore.kt:28`); `serviceConnected()` (`Nets.kt:284`) | запущено ли ядро; не значит, что туннель пропускает трафик |
| VPN-сеть активна | `tunnelNetwork()` (`Nets.kt:60-64`) | у приложения есть сеть `TRANSPORT_VPN` по умолчанию |
| URL-тест текущего соединения | `HomeViewModel.testConnection` (`simple/home/HomeViewModel.kt:331`) → `UrlTestRunner.runCurrent` (`bg/test/UrlTestRunner.kt:48-78`, `testCurrent`) | «Сайты через VPN»: задержка >0 ок, <0 сбой, null нет ответа (`DeviceRepairChecks.vpnSites`, `:551-562`) |
| DNS через VPN | `vpnDns` (`DeviceRepairChecks.kt:530-548`) | имя резолвится на VPN-сети; `APP_BYPASSES_VPN` если VPN-сети у приложения нет |
| Интернет без VPN | `NetworkProber.probe(network, config)` (`NetworkProber.kt:125-142`), `internet()` (`DeviceRepairChecks.kt:173-201`) | физическая сеть отвечает на нейтральные адреса (регимы NO_INTERNET / WHITELIST / открытая) |
| Режим сети | `NetworkRegimeWatcher` в `:bg` (D6), `Regime` | белые списки обнаружены или нет |
| Другое VPN | `otherVpnActive` (`DeviceRepairChecks.kt:278-285`) | прямой путь недоступен по правам |
| Сервер отвечает | `servers()` (`DeviceRepairChecks.kt:378-414`), `TestSessionClient` | задержки отдельных серверов |

## 4. Как отличить «туннель сломан» от «backend недоступен»

Рекомендуется не сочинять отдельную диагностику, а при **неудаче** доставки по очереди собрать три факта (первые два — по одному запросу `GET /health` или самой отправке):

- `V` — запрос к backend через ядро (путь VPN) успех/нет;
- `D` — тот же запрос напрямую через физическую сеть успех/нет (ошибка привязки = «прямой путь недоступен», отдельное значение);
- `P` — физическая сеть вообще отвечает (проба `NetworkProber` или любой недавний успех `internet()`) — у `:bg` это уже посчитано наблюдателем.

| V | D | P | Вывод |
|---|---|---|---|
| успех | — | — | доставлено |
| сбой | успех | да | туннель сломан или домен backend вырезан маршрутом (backend жив) |
| сбой | сбой | да | backend недоступен (или закрыт цензурой с обеих сторон) |
| сбой | сбой | нет | нет сети; журнал, повтор позже |
| сбой | недоступен (чужое VPN/`EPERM`) | — | неопределённо; различать только по URL-тесту «Сайты через VPN» |

Чтобы отделить «туннель сломан» от «маршрут не пускает домен backend», при `V = сбой, D = успех` один раз спросить URL-тест текущего соединения (`UrlTestRunner.runCurrent`): если он >0, туннель жив, проблема в маршруте к backend; если <0 — туннель сломан. Всё это нужно только для статуса в настройках и записи в журнал: уведомлений о недоставке по решению карты нет.

Ограничения:
- Не использовать единичный сбой как вердикт: «Починка» делает повторную проверку (`secondLook`, `DeviceRepairChecks.kt:136-150`); телеметрия может обойтись без неё, достаточно записать оба результата в журнал.
- Резолв домена backend в обоих путях лучше делать отдельно и записывать результат DNS (ядро и `network.getAllByName` могут отличаться).

## 5. Что менять в других тикетах карты

- Контракт клиента (доставка): зафиксировать порядок «через ядро (mixed inbound / tun) → прямой клиент с `socketFactory` физической сети → журнал». Прямой клиент должен жить в `app/src/main`, а не в `simple` (`NetworkProber` сейчас в `simple` и требует `SimpleConfig`).
- Нужна явная маршрутизация домена backend в правилах ядра (иначе «через VPN» может уйти `direct` или `block`); решить в тикетах о конфигурации.
- Отправка из `:bg`/UI: брать состояние сервиса через `serviceConnected()`, сеть — `SagerNet.underlyingNetwork`; из `:watch` не слать.
- Проверить на эмуляторе то, что здесь «не проверено»: (а) прямой запрос из UI-процесса при включённом VPN и `allowBypass=false` в include- и exclude-режимах, (б) то же при Always-on + lockdown, (в) поведение при VPN другого приложения.
