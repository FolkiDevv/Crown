# Прямая отправка мимо туннеля: проверка на эмуляторе

Тикет: FolkiDevv/Crown#75 (карта #56). Проверяет выводы, помеченные «не проверено» в исследовании
«Маршрут отправки телеметрии при включённом VPN» (#61, ветка `research/telemetry-delivery-route`).

## Как проверяли

- Зонд — только в debug-сборке: `app/src/debug/` (`DirectSendProbe$Main` в UI-процессе, `DirectSendProbe$Bg` в `:bg`).
  По `am broadcast` каждый процесс делает три запроса и пишет итог в `files/probe.log` и logcat (`CrownProbe`):
  - `bound` — OkHttp с `Proxy.NO_PROXY`, `socketFactory` и `dns` физической сети (`SagerNet.underlyingNetwork`),
    то есть как `NetworkProber.client`;
  - `default` — тот же клиент без привязки (маршрут uid приложения: tun или нет);
  - `rawbind` — `Network.bindSocket` и TCP-connect, чтобы видеть, где возникает `EPERM`.
- Эмулятор: Android 17 (API 37), x86_64. Сборка: коммит зонда в этой ветке, `app:assembleOssDebug`.
- Стенд: HTTPS-сервер на хосте, два порта: «direct» и «tunnel». Прокси — shadowsocks (sing-box в Docker); он
  перенаправляет TEST-NET-адрес `198.51.100.75:18143` на порт «tunnel». Три цели:
  - **L** — `https://10.0.2.2:18143` (хост). У tun Crown маршрут `10.0.0.0/8 throw`, поэтому L никогда не идёт в tun;
  - **T** — `https://198.51.100.75:18143`: дойти можно только через туннель (ответ `arrived-tunnel`); напрямую
    адреса нет (сброс через 5 с). Это доказывает, что `bound` действительно идёт мимо tun;
  - **G** — `https://www.gstatic.com/generate_204` (публичный HTTPS).
- `allowBypass` выключен во всех случаях (`VpnTransportInfo bypassable=false` в `dumpsys connectivity`).

## Итог

| Режим | Кто в VPN (`Uids` VPN-сети) | Прямой запрос UI | Прямой запрос `:bg` | Чем доказано |
|---|---|---|---|---|
| Без VPN | — | проходит | проходит | L, G: 200/204 |
| VPN Crown, Авто (без per-app) | все | **проходит** | **проходит** | `rawbind` OK; L, G — OK; T: `default` = `arrived-tunnel`, `bound` не доходит |
| VPN Crown, include («Только выбранные» = Chrome + Crown) | Chrome, Crown | **проходит** | **проходит** | то же |
| VPN Crown, exclude («Приложения без VPN» = Chrome) | все, кроме Chrome | **проходит** | **проходит** | то же |
| Always-on Crown + «Блокировать без VPN», VPN включён | все | **проходит** | **проходит** | то же; правила lockdown: `UIDs 1-10256, 10258-20256, 20258-99999` — uid Crown (10257) исключён |
| Always-on Crown + lockdown, VPN Crown отключён | VPN нет | проходит (и `default` тоже) | проходит | L, G — OK; контроль: shell-uid `nc 10.0.2.2` → `connect: Permission denied` |
| VPN другого приложения (Crown не владелец), Crown в нём | все | **нет: `EPERM`** | **нет: `EPERM`** | `Binding socket to network 101 failed: EPERM (Operation not permitted)` за 1–11 мс; `default` идёт через чужой VPN |
| VPN другого приложения, Crown исключён из него | все, кроме Crown | проходит | проходит | L, G — OK |

Не проверялось: «Crown вне собственного VPN» (классический include без Crown или exclude с Crown). Строка «чужой VPN
исключает Crown» показывает то же правило netd: если uid не под защищённым VPN, привязка разрешена. Android
старше 17 не проверялся: на машине нет других образов.

## Что из этого меняется для доставки

1. Подтверждено: прямой клиент с `socketFactory` и `dns` физической сети работает из UI и из `:bg` во всех режимах
   VPN Crown, в том числе в include/exclude и при Always-on с lockdown. `allowBypass` и `protect()` не нужны.
   Запрос действительно идёт мимо tun (цель T).
2. Lockdown Crown не мешает: владелец always-on исключён из правил блокировки, даже когда его VPN отключён.
   Отдельной ветки для lockdown в доставке не нужно.
3. **Чужой VPN — новое.** `EPERM` возникает при `bindSocket`, синхронно. Но если в адресе backend стоит имя, первым
   выполняется `network.getAllByName`. Он падает **раньше и медленнее**: `UnknownHostException` / `EAI_NODATA` примерно
   через 10 с, а не `EPERM`. Без проверки заранее доставка прочитает это как «backend недоступен» или «нет DNS» и
   потеряет 10 с. Значит:
   - перед прямой попыткой проверять «чужой VPN» и при нём сразу ставить `D = недоступен (чужой VPN)`, без запроса;
   - признак — **`activeNetwork` процесса имеет `TRANSPORT_VPN`, а сервис Crown не подключён** (`serviceConnected()`
     ложно). Проверка `allNetworks.any { VPN }`, как в `DeviceRepairChecks.otherVpnActive`, видит чужой VPN, даже
     когда он Crown не охватывает (в этой строке прямой путь работает). Для доставки она слишком грубая;
   - `EPERM` при привязке (если проверка заранее ошиблась) — то же значение «прямой путь недоступен».
4. Таблица решений из раздела 4 исследования #61 верна. Строка «сбой | недоступен (чужое VPN/`EPERM`)» теперь
   определяется заранее, по `activeNetwork`.
5. Мелочь стенда: tun Crown исключает частные диапазоны (`10/8`, `172.16/12` по частям, `192.168/16` — `throw`).
   Backend на частном адресе пошёл бы мимо туннеля и при «сначала через VPN». Для публичного backend это не важно.

## Как повторить

```bash
# сборка: bash $KIT/run-build.sh <out> <sha этой ветки> direct-send-probe-1 app:assembleOssDebug
adb install -r Crown-*-x86_64-debug.apk
# запуск зонда (в одинарных кавычках для shell устройства: в имени класса есть $)
adb shell "am broadcast -n 'dev.folki.crown.debug/dev.folki.crown.probe.DirectSendProbe\$Main' -f 0x20 \
  -a dev.folki.crown.probe.RUN --es url https://10.0.2.2:18143/p --es tag t1"
adb shell "am broadcast -n 'dev.folki.crown.debug/dev.folki.crown.probe.DirectSendProbe\$Bg' -f 0x20 \
  -a dev.folki.crown.probe.RUN --es url https://10.0.2.2:18143/p --es tag t1"
adb exec-out run-as dev.folki.crown.debug cat files/probe.log
```

`-f 0x20` (`FLAG_INCLUDE_STOPPED_PACKAGES`) нужен после `pm clear`. Always-on и lockdown включали через Настройки →
VPN → шестерёнка Crown (`settings get secure always_on_vpn_app` / `always_on_vpn_lockdown` показывают состояние).
В роли «чужого VPN» — релизная сборка Crown (`dev.folki.crown`, другой uid) с тем же shadowsocks-сервером.
