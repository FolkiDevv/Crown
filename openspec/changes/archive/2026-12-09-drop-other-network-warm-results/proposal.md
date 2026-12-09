# Proposal

> **Категория:** скорость · **Приоритет:** низкий–средний · **Проверка:** по коду (Crown и ядро); на эмуляторе не
> воспроизводилось, величина эффекта — оценка · **Код:** upstream (новые точки правки в `ConfigGenerator`, `AutoSelectorPlan`, `SettingsMapper`) + Crown ·
> **Объём:** M

## Why

### Находка
При сборке конфига автовыбора `ConfigGenerator` передаёт ядру `warm` — сохранённые результаты проверок участников
(`app/src/main/java/io/nekohasekai/sagernet/outbound/config/ConfigGenerator.kt:1026-1034`, `:1057`):

```kotlin
// ConfigGenerator.kt:1027-1033
// A direct result does not describe a member reached through the upstream.
if (!viaUpstream && AutoSelectorPlanner.hasLatencyResult(member.latency) && member.latencyAt > 0) {
    val age = builtAt - member.latencyAt
    if (age >= 0 && age <= AutoSelectorPlanner.resultValiditySecs(member.latency)) {
        // rtt 0 is how the core reads "known bad" rather than "never measured".
        warm.add(jsonObjectOf("tag" to tag, "rtt" to (if (member.latency > 0) member.latency else 0), "age" to age))
```

Отбор — только по возрасту: успех годен сутки (`AutoSelector.SUCCESS_VALIDITY_SECS = 86400`,
`outbound/types/AutoSelector.kt:315`), провал — час (`AutoSelectorPlan.kt:543-548`). В какой сети результат получен, не
проверяется. Ядро отбрасывает записи старше окна выборки участника (`restoreWarm`, `protocol/group/autoselector.go:401-421`
в throneproj/sing-box `75157d5803e7`; окно — `interval × (passiveProbeStretch + 1)` или `bench_interval × 2`, `:365-372`).
У управляемого «Авто» `interval` 300 с и `bench_interval` 600–1800 с, значит в выбор попадают результаты до 20–60 минут
давности. Сразу после старта ядро ранжирует по ним и выбирает (`start`, `:574-600`). После `restoreWarm` ядро ставит
всем участникам `networkAt = now` (`:380-384`): восстановленные записи не считаются лучшим временем, но, как сказано там
же, «feed the average and the first pick». Сеть, в которой запускается ядро, сменой не считается (`sweepPending` не
ставится), так что обхода всех участников в новой сети после старта нет.

Без `warm` первый выбор и активный набор задаёт порядок участников в сборке (`s.tags`: `start`, `:577-581`;
`refreshActiveSetLocked`, `:1665-1668`), а при отсутствии выбора по `warm` — сохранённый выбор из cache file или первый
участник (`:606-615`). Порядок сборки строит `AutoSelectorPlan` по тем же сохранённым результатам со сроком суток
(`effectiveLatency`, `AutoSelectorPlan.kt:543-565`). Поэтому одно отбрасывание `warm` первого выбора не меняет: быстрый
в прошлой сети сервер остаётся первым в `s.tags`.

Простой интерфейс уже не показывает такие результаты в «Серверах» и на главной (#94, `simple/servers/LatencyFreshness.kt`):
пинг из другой физической сети или старше 10 минут считается непроверенным. Автовыбор этой поправки не получил.

Что знает `:bg` о текущей сети при сборке:
- `RegimeStore.currentNetworkSince()` (`simple/regime/RegimeStore.kt:66-69`, ключ `simple_network_since` в DataStore):
  с какого момента работающая VPN-сессия видит текущую физическую сеть; пишет `NetworkRegimeWatcher` (`:279-283`). При
  перезапуске внутри сессии (пересборка, смена режима) он известен. При новом подключении после смены сети с выключенным VPN
  там handle прошлой сети, и функция вернёт null.
- Метка UI из #94 (`LatencyNetwork`, SharedPreferences `simple_ui`) — только процесса UI; из `:bg` её читать нельзя надёжно.
- `SagerNet.underlyingNetwork` в `:bg` — текущий handle без времени.

### Влияние
Оценка по коду, не замер:
1. **Первый выбор.** После перехода Wi‑Fi → мобильная сеть (или в зону белых списков) и подключения в течение часа первым
   выбирается сервер, быстрый по результату Wi‑Fi. Если здесь он не отвечает, первые соединения ждут до конца первого раунда
   (до одного срока проверки, 5 с; раунд запускается сразу, `loop`, `:752-756`). `dial_retries` 2 и пассивная оценка часть
   соединений спасают.
2. **Активный набор.** Ядро сразу проверяет только активный набор — первые `active_size` (у «Авто» 8) по рейтингу
   (`refreshActiveSetLocked`, `:1661-1676`). Рейтинг при старте построен по чужим результатам. Сервер, упавший в той сети,
   но рабочий здесь, стоит в рейтинге низко и ждёт ротации запасных (`bench_interval`, 10–30 мин). Обход «всех, кто не
   проверен в новой сети» (`sweepStale`) запускается только по смене сети после старта. Это следствие прослежено по коду,
   но на стенде не проверялось.

### Как установлено
По коду Crown и ядра (throneproj/sing-box `75157d5803e7` с патчем `core-patches/sing-box/0001`, который этих мест не меняет).

## What Changes
1. (рекомендуется) Порог `cutoff` для управляемого «Авто»: результаты, полученные раньше начала текущей физической сети,
   ядру не передаются как `warm`. Порог выбирает Crown через новую точку правки (`SimpleHooks.warmCutoff(selectorId,
   builtAt)`, в `ConfigGenerator` рядом с `builtAt`):
   - если сохранённый handle (`RegimeStore`) — текущая сеть, порог — начало этой сети (`currentNetworkSince()`, мс → с);
   - если сохранён handle другой сети или сеть неизвестна, порог — `builtAt`: `warm` не передаётся вовсе. Это обычный
     случай нового подключения после смены сети с выключенным VPN: `ConfigGenerator` работает раньше
     `SimpleHooks.onServiceStarted()` (`SimpleHooks.kt:55`), и в `simple_network_since` ещё handle прошлой сети. Так же
     поступает и UI (`LatencyFreshness.kt:50-55`, `:70-76`: другой handle — `since = now`);
   - в классическом интерфейсе и для неуправляемых селекторов — без изменений (порог 0).
2. (рекомендуется, вместе с п. 1) Тот же порог для порядка сборки — в самом планировщике, а не отдельным `rerank` перед
   стартом: `ConfigGenerator` строит сборку заново через `AutoSelectorPlanner.plan` → `orderMembers`
   (`AutoSelectorPlan.kt:448-467`), который ставит сначала сохранённый `pool`, а затем опускает провалившихся (срок часа) и
   превысивших предел (срок суток) по `effectiveLatency`; `needsRankingOrRerank` (`AutoSelectorProfiles.kt:139-146`)
   вызывает `rerank(id)` без исключений. Любой `rerank(id, untrusted)` до сборки они перепишут. Поэтому планировщик
   получает порог из `SelectorStore` — метод `fun staleBefore(selectorId: Long, now: Long): Long = 0L` (`SettingsMapper.selectorStore()`; для управляемого
   «Авто» — тот же порог, что в п. 1, через `SimpleHooks`):
   - в `orderMembers`, `sortByLatency`, понижении и `buildChanged` (`AutoSelectorPlan.kt:309`, иначе `finishEarly` пересоберёт из-за участника, «работавшего» в прошлой сети) результат с `latencyAt` раньше порога считается непроверенным;
   - сохранённый `pool` как исходный порядок не берётся, если `poolRankedAt` раньше порога (его ранжировали в другой
     сети) — порядок строится по действующим результатам, непроверенные — в порядке групп;
   - `needsRanking` / `unmeasuredCandidates` порог не учитывают: лишнего замера перед стартом нет, участников в новой
     сети проверяет ядро.
   Без этого п. 1 первого выбора и активного набора не меняет (см. «Находка»). Сохранённый выбор из cache file
   (`:606-615`) позиционный (теги `pool-chain-N` зависят от порядка) — при реализации проверить, включён ли cache file в
   конфиге Crown, и если да, не давать ему вернуть выбор прошлой сети.
3. По желанию: чтобы порог «начало сети» срабатывал и при первом подключении, писать время первого появления handle в
   `:bg` с момента запуска процесса (слушатель `DefaultNetworkListener` в `SagerNet.kt:97-100`, при пустом
   `SagerNet.underlyingNetwork` — активная не-VPN сеть), а не только из `NetworkRegimeWatcher`. Тогда нужно учесть, что
   `simple_network_since` читает и счётчик «Работают в этой сети» (`HomeViewModel.kt:194`): значение станет раньше, но
   по-прежнему в той же сети.

Для пулов больше `buildLimit` (300) п. 2 меняет и состав сборки: результаты прежней сети не решают, кто войдёт в первые
300, — входят лучшие по результатам текущей сети, затем по порядку групп. Замер перед стартом из-за этого не добавляется.

Проверка: стенд с двумя сетями эмулятора, где сервер A отвечает только в Wi‑Fi, а сервер B — только в мобильной сети; в
группе B стоит перед A. В Wi‑Fi подключиться и дождаться сохранения результатов (≥ 60 с), отключить VPN, выключить Wi‑Fi,
подключиться в мобильной сети. До: в `core.log` строка `restored health for N`, первый выбор — A, переход на B после
первого раунда. После: строки `restored health` нет, порядок сборки — порядок группы, первым выбирается B. Время до первого
успешного соединения через «Авто» — до и после, по 5 прогонов.

## Capabilities

### New Capabilities
(нет)

### Modified Capabilities
- `auto-selector`: «Automatic node selection» — сценарий «старт в другой сети»: сохранённые результаты, полученные в другой
  физической сети, не используются для первого выбора.

## Impact
- **Код:** `outbound/config/ConfigGenerator.kt` (новая точка правки — порог для `warm`), `simple/SimpleHooks.kt`,
  `simple/regime/RegimeStore.kt`; для п. 2 — `outbound/config/AutoSelectorPlan.kt` (`staleBefore` в `orderMembers`,
  `sortByLatency`, выбор исходного `pool`; интерфейс `SelectorStore`) и `database/SettingsMapper.kt`
  (`DatabaseSelectorStore` отдаёт порог); для п. 3 — `SagerNet.kt` (`:bg`) или `simple/regime`.
- **Upstream:** новые точки правки (зарегистрировать в `tools/diagnostics/upstream_touch_points.py`): в `ConfigGenerator.kt`
  (порог для `warm`; там уже есть точки 22 и 24, но не для этого места), в `AutoSelectorPlan.kt` (точек правки нет; порог —
  метод `SelectorStore` с нулём по умолчанию, поведение upstream не меняется) и в `SettingsMapper.kt` (`selectorStore`;
  точка 24 есть, но не для этого места).
- **Ядро throne, сборка, инструменты:** не затрагиваются; поле `warm` и его `age` уже есть.
- **Риски:** холодный старт там, где результаты были верны (та же сеть, но новый handle после переподключения Wi‑Fi): ядро
  начнёт с исходного порядка и первого раунда, как без `warm`; это стоит до одного срока проверки.
- **Проверка исправления:** JVM-тесты: запись с `latencyAt` раньше порога не попадает в `warm`, позже — попадает; другой
  сохранённый handle — порог `builtAt`; `AutoSelectorPlanner.plan` с `staleBefore`: участник с провалом раньше порога не
  опускается, `pool` с `poolRankedAt` раньше порога не задаёт порядок, `needsRanking` не меняется; стенд выше.
