# Падения, которые CrashHandler не видит

Исследование для тикета FolkiDevv/Crown#60 (карта #56). Вопрос: что Android и ядро на Go дают структурно, без сырого журнала, о падениях вне `CrashHandler`; какие поля слать событием; как считать сигнатуру; что нужно backend для символизации.

Метки: **[док]** — прямо в документации или исходниках по ссылке; **[вывод]** — мой вывод из источников; **[проверить]** — не подтверждено, нужна проверка на сборке.

## Коротко

- Для Android 11+ (API 30+) почти всё, кроме паник Go, читается из `ApplicationExitInfo` при следующем старте процесса. Для API 24–29 причин смерти нет вообще; остаётся только вывод «процесс умер нештатно» по маркеру.
- Паника Go в `:bg` — это `exit(2)`, а не сигнал: на API 30+ она видна как `REASON_EXIT_SELF`, status 2, **без трассы**. Трассу даст только `debug.SetCrashOutput` в ядре (нужна небольшая правка ядра, Go в ядре новее 1.23).
- Сигнатуру можно считать на клиенте по именам (в APK `-dontobfuscate`), но стабильнее считать на backend после retrace; для этого нужен `mapping.txt` каждого выпуска (тикет `keep-r8-mapping-for-releases`).
- Нативные кадры ядра без символов: ядро собирается с `-s -w`. Нужны build-id и несжатая копия `libthrone.so` на выпуск.

## 1. Что есть на каждой версии Android

`ActivityManager.getHistoricalProcessExitReasons(package, pid, maxNum)` — API 30 [док: developer.android.com/reference/android/app/ActivityManager#getHistoricalProcessExitReasons]. Записи в кольцевом буфере системы, самые новые первыми. В AOSP на пакет хранится 16 записей (`config_app_exit_info_history_list_size = 16`) [док: AOSP `core/res/res/values/config.xml`]; записи всех трёх процессов приложения делят эти 16. Поэтому читать надо при каждом старте любого процесса и помнить отметку времени последней отправленной.

Поля `ApplicationExitInfo` (все с API 30, если не сказано иное) [док: developer.android.com/reference/android/app/ApplicationExitInfo]:

| Поле | Что даёт | Годится для события |
|---|---|---|
| `getReason()` | причина (таблица ниже) | да, число и имя |
| `getStatus()` | код `exit()` или номер сигнала | да |
| `getProcessName()` | `:bg`, `:watch`, основной | да |
| `getImportance()` | важность процесса до смерти (foreground service, cached и т.д.) | да |
| `getTimestamp()` | время смерти, мс | да |
| `getPss()`, `getRss()` | последняя выборка памяти, КБ; 0, если не успели снять | да, с оговоркой |
| `getDescription()` | текст от системы; формат не гарантирован | коротким, как подсказка |
| `getProcessStateSummary()` | до 128 байт, записанные процессом заранее (`setProcessStateSummary`) | да, см. раздел 5 |
| `getTraceInputStream()` | трасса ANR (текст) или tombstone (protobuf, с API 31) | только извлечённая сигнатура |
| `getPid()`, `getRealUid()` и др. | | не нужны |

Причины и версии [док: тот же URL]:

| Вид | Что приходит | С какого API |
|---|---|---|
| Java-падение | `REASON_CRASH` (4) | 30 |
| нативное падение | `REASON_CRASH_NATIVE` (5); трасса tombstone только с 31 | 30 / 31 |
| ANR | `REASON_ANR` (6), трасса `getTraceInputStream` | 30 |
| нехватка памяти | `REASON_LOW_MEMORY` (3), если устройство умеет сообщать (`ActivityManager.isLowMemoryKillReportSupported()`); иначе `REASON_SIGNALED` (2) со status 9 (SIGKILL) | 30 |
| превышение предела памяти (Android 17) | `REASON_MEMORY_LIMITER` (17), `REASON_ANOMALY` (18); в документации помечены «version 37.2» | 37.2 |
| убийство сигналом | `REASON_SIGNALED` (2), status = номер сигнала | 30 |
| выход самим процессом | `REASON_EXIT_SELF` (1), status = код выхода | 30 |
| прочее | `REASON_OTHER` (13), `REASON_FREEZER` (14, API 33), `REASON_PACKAGE_UPDATED` (16, API 34) и др. | 30+ |

Для новых констант (17, 18) в коде использовать числа, а не имена, пока `compileSdk` их не знает. Под API 30 пользователь, смахнувший приложение, даёт `REASON_USER_REQUESTED` (10); обновление приложения до API 34 тоже маскировалось под него — такие записи не падения, их отфильтровать [док].

**API 24–29.** `ApplicationExitInfo` нет. Что остаётся [вывод]:
- Java-падения: свой `CrashHandler` в любом из трёх процессов (уже есть маркер `CrashReport`).
- Нештатная смерть без причины: маркер «процесс жив» (файл создаётся при старте `:bg`, удаляется при штатной остановке; найден при следующем старте = процесс умер нештатно, причина неизвестна). Это событие `unknown_death` без полей, кроме версии, процесса, времени и последнего известного состояния ядра.
- ANR: системных данных нет (`/data/anr` приложению недоступен). Свой сторожевой поток в основном процессе («пинг» главного `Looper`) возможен, но даёт ложные срабатывания и ничего для `:bg`; не рекомендую для первой версии.
- Нативные падения: нет tombstone и нет причины; Go-часть закрывается правкой ядра (раздел 3), остальное — маркер.

Это допустимая потеря: на API 24–29 телеметрия видит Java-падения и «процесс умер нештатно», на 30+ — причину. Доля устройств 24–29 в этом проекте неизвестна, решать после первых данных.

## 2. Java и Kotlin, необработанное исключение

В каждом из процессов уже стоит `CrashHandler` (`app/src/main/java/io/nekohasekai/sagernet/utils/CrashHandler.kt`): пишет маркер `CrashReport.record(...)` (тип исключения, процесс, время), затем передаёт сбой системному обработчику. Структурно доступно:

- класс исключения, цепочка `cause` (только классы), стек (`StackTraceElement`: класс, метод, файл, строка), имя потока, процесс;
- сообщение исключения (`getMessage`) в событие не слать: в нём бывают адреса, пути, куски конфигурации. Если нужен диагностический минимум, то только для небольшого белого списка классов (например, `SQLiteException` без текста запроса).

Номера строк после R8 неверны (`app/proguard-rules.pro`: `-dontobfuscate`, `-keepattributes SourceFile`; AGP 8.6+ сохраняет `LineNumberTable`, но R8 переписывает его в позиции 1, 2, 3…) [док: developer.android.com/build/shrink-code, строка таблицы AGP 8.6; `openspec/changes/keep-r8-mapping-for-releases/proposal.md`]. Имена классов и методов остаются настоящими. Из этого:

- Поля события: `kind=java`, `process`, `thread` (категория: main/binder/pool/other), `exception` (класс), `causes` (классы, до 3), `frames` (до ~12: класс, метод, строка как есть), `build` (versionCode + флейвор), `sdk`.
- Для `REASON_CRASH` из `ApplicationExitInfo` стека нет вообще: если сбой Java, а маркер потерян (процесс убит во время записи), получим только факт. Источником стека остаётся наш обработчик.
- Особый случай: сбои, которые Android доставляет в приложение сам (например, `ForegroundServiceDidNotStartInTimeException`, `RemoteServiceException`) проходят через тот же `UncaughtExceptionHandler`, отдельной работы не требуют [вывод].
- Сбой базы данных (`DataGate.onUncaught`) сейчас специально без маркера. В телеметрии это отдельный `kind=data_unavailable`, не падение (сделать явно, чтобы не потерять).

## 3. Паника Go (ядро `:bg`)

Что происходит по исходникам Go (`src/runtime/panic.go`, `fatalpanic`): неперехваченная паника печатает трассу и вызывает `exit(2)`; только при `GOTRACEBACK=crash` вызывается `crash()` (SIGABRT, нативный tombstone) [док]. Следовательно [вывод]:

- В `:bg` паника в горутине = процесс завершился с кодом 2. На API 30+ `ApplicationExitInfo`: `REASON_EXIT_SELF`, status 2. Код 2 нигде больше в приложении не используется (наш обработчик выходит с кодом 10 через `exitProcess(10)`; `Process.killProcess` даёт SIGKILL) — это однозначный признак паники или `fatal error:` рантайма (`concurrent map writes`, `out of memory` и т.п.). Нужно проверить на эмуляторе: `kill -SEGV` и принудительная паника [проверить].
- Что доступно из паники в Java: ничего. В gomobile паника во вызове из Kotlin не превращается в исключение: код ядра сам пишет «a panic inside a gomobile call takes the process down» (`core/mobile/routetest.go`), и `recover` стоит только в `CheckConfig`, `routetest`, `scan` [ядро Throne `8c91ac4c`]. Прочие вызовы и горутины sing-box необработанные.
- Трасса: `golang.org/x/mobile` при инициализации перенаправляет fd 1/2 в logcat, тег `GoLog` [док: golang/mobile `internal/mobileinit/mobileinit_android.go`]. Рантайм пишет трассу прямо в fd 2, но читает pipe отдельная горутина, а процесс сразу завершается `exit(2)`, поэтому хвост трассы в logcat может потеряться [вывод, проверить]. Logcat после рестарта читать нельзя (кольцо вымывается, это уже отмечено в `record-background-process-deaths`).
- Рабочий способ: `runtime/debug.SetCrashOutput(f, CrashOptions{})` (Go 1.23) — рантайм дублирует дескриптор файла и пишет в него полный фатальный отчёт синхронно, «для всех неожиданных падений, не только горутин с `recover`» [док: go.dev/doc/go1.23, pkg.go.dev/runtime/debug#SetCrashOutput]. Ядро объявляет `go 1.27` (`core/go.mod`), так что API доступен. Нужны: экспортируемая функция в `core/mobile` вроде `SetCrashFile(path string)`, вызов из `CoreRuntime.kt` до запуска ядра, и `debug.SetTraceback("all")`. Файл перезаписывается/пустой при штатном старте; при старте `:bg` непустой файл = было падение. Это правка репозитория `throneproj/Throne` (форк/патч в `THRONE_CORE_REF`), в самом Crown только чтение файла. В `core/` сейчас `SetCrashOutput` и `GOTRACEBACK` не используются (поиск по репозиторию).
- Ограничение: фатальный сигнал в нативном коде, не в Go (cgo, `libc`), в Go-обработчике превращается либо в «unexpected signal» (попадёт в тот же файл), либо уходит в debuggerd (раздел 4).

Поля события `kind=go_panic`: первая строка (`panic: ` + класс значения; текст значения не слать — может содержать адрес или данные), `fatal error:` строка (рантаймные ошибки — фиксированный текст, слать), стек горутины-виновника: функции и файлы:строки (пути с `-trimpath` без каталога сборки), число горутин, версия ядра (`THRONE_CORE_REF`). Остальные горутины не слать.

## 4. Нативное падение

`REASON_CRASH_NATIVE` на API 30+; на API 31+ `getTraceInputStream()` возвращает tombstone в protobuf по схеме `debuggerd/proto/tombstone.proto` [док: ApplicationExitInfo.getTraceInputStream; AOSP]. Трассы лежат в общем кольце и могут быть вытеснены падениями других приложений, тогда `null`. Читать надо при первом же старте.

Структура `Tombstone` (точные имена полей из `tombstone.proto`, AOSP main):
- годится для события: `arch`, `signal_info` (`number`, `name`, `code`, `code_name`, `has_fault_address`, `fault_address` — только как «адрес около нуля / нет»), `abort_message`, `process_uptime` (секунды от старта процесса до падения, хорошо отделяет «упал на старте» от «упал после часа»), `threads[tid].current_backtrace` только потока `tid` (`BacktraceFrame`: `rel_pc`, `function_name`, `function_offset`, `file_name`, `file_map_offset`, `build_id`), `build_fingerprint` (не нужен, достаточно `Build.FINGERPRINT`, если нужен вообще).
- не слать: `command_line`, `open_fds`, `log_buffers` (там куски logcat), `memory_dump`/`registers`/`fault_adjacent_metadata` (содержимое памяти), `crash_details`, `selinux_label`, `memory_mappings` целиком (нужен только `build_id` модуля кадра).

Что получим от ядра на деле: `libthrone.so` собирается gomobile с `-ldflags "-s -w"` (`script/build_android.sh` в Throne), то есть без `.symtab` и DWARF. Значит `function_name` для кадров ядра будет пустым, останется `rel_pc` + `file_name` (путь `.so`) + `build_id`. Дополнительно у Go нет `.eh_frame` для своих функций, поэтому нативный размотчик в Go-кадрах часто останавливается: стек в tombstone для ядра ненадёжен [вывод, проверить на реальном tombstone с `SIGSEGV` в ядре]. Есть ли GNU build-id в `libthrone.so` — тоже [проверить] (`readelf -n` на `.so` из AAR; если нет, build-id в tombstone пуст и придётся ключевать по `versionCode` + ABI).

На API 30 (tombstone в `getTraceInputStream` не отдаётся) остаются только `reason`, `status` (номер сигнала), `description`, `process_uptime` недоступен.

Поля события `kind=native`: `signal` (имя), `code_name`, `fault` (`null`/`near_zero`/`other`), `abort_message` (если есть, до 200 символов, прогнать через редактирование), `uptime_s`, `frames` до 12: `module` (basename `.so`), `rel_pc`, `build_id`, `function` (если есть), `main_thread` (флаг), `process`.

## 5. ANR

`REASON_ANR` на API 30+; `getTraceInputStream()` отдаёт текстовый дамп потоков (формат ART: `----- pid N at ... -----`, `Cmd line:`, затем потоки `"main" prio=5 tid=1 Blocked`, кадры `at класс.метод(Файл.java:строка)`, у нативных `native: #00 pc ... /lib (func+off) (BuildId: ...)`) [вывод по виду трассы; формат нигде в API не обещан — разбирать терпимо, неразобранное = «без трассы»]. Трасса включается и в запись другой смерти, если ANR был раньше, но процесс оправился [док]. В API 37 добавлен `getAnrInfo()` (ANR-тип) [док]; пока не нужен.

Для `:bg` ANR — это таймауты службы (запуск/выполнение службы, `startForeground`), для основного процесса — ввод и главный поток. Поля события `kind=anr`: `process`, `importance`, `description` (системная фраза типа «executing service ...» — класс службы оставить, остальное отбросить), `main_frames` до 12 верхних кадров главного потока (класс.метод), `main_state` (Blocked/Native/Waiting/Runnable), `blocked_on` (владелец монитора: имя потока, если указан), `uptime` не доступен. Остальные потоки не слать. Чем помогает: у ANR «верхний кадр главного потока» почти всегда уже даёт группу.

`setProcessStateSummary(byte[])` (до 128 байт, без PII, с троттлингом) [док: ActivityManager.java в AOSP + доки] позволяет процессу заранее оставить «что я делал»: код состояния ядра (`:bg`), `coreRunning`, версия ядра (число), давность последнего импорта подписки, последний уровень `onTrimMemory`. Читается из `ApplicationExitInfo.getProcessStateSummary()`. Это единственный канал «последнего состояния» без файла; для API 24–29 то же самое делает файл-маркер. Менять нечасто (при смене состояния, не по таймеру).

## 6. Убийство `:bg` системой (память и пр.)

Виды [док: ApplicationExitInfo]:
- `REASON_LOW_MEMORY` — lmkd, только на устройствах с отчётом; иначе `SIGNALED/9` неотличимо от других SIGKILL (в том числе «Остановить» в настройках отдаёт `USER_REQUESTED`, но вендорские убийцы дают `SIGNALED/9`).
- `REASON_EXCESSIVE_RESOURCE_USAGE`, `REASON_FREEZER`, `REASON_OTHER` с `description`.
- Android 17: `REASON_MEMORY_LIMITER` и `REASON_ANOMALY`; в существующем предложении для той же ситуации называли `REASON_OTHER` с описанием `MemoryLimiter:AnonSwap` — принимать оба.
- «Не падение»: `USER_REQUESTED`, `USER_STOPPED`, `PACKAGE_UPDATED`, `PACKAGE_STATE_CHANGE`, `PERMISSION_CHANGE`, `EXIT_SELF` со статусом 0 — в падения не считать (отдельный счётчик допустим, но не сигнатура).

Поля события `kind=system_kill`: `reason`, `status`, `importance`, `rss_kb`, `pss_kb` (оговорка: последняя выборка, может быть 0), `description` (усечённое), `process`, `process_state_summary` (разобранное). Сигнатура: `reason` + `status` + `importance` + `process`; для памяти полезна корзина `rss` (округление до 128 МБ), чтобы видеть «процесс разросся», а не группировать по точному числу. Для интерпретации «разросся ли Go» полезно, чтобы `:bg` периодически (раз в минуту, только при изменении корзины) писал в summary корзину Go heap из `runtime.MemStats` — дешёвая правка ядра, если нужно.

Для API 24–29: `onTrimMemory`/`onLowMemory` как живой сигнал (`ComponentCallbacks2`, есть всегда); их значение можно сохранить в файл-маркер. Причины смерти нет, поэтому «убийство системой» и «падение ядра» неразличимы; событие `unknown_death`.

## 7. Сигнатура для группировки

Правило: сигнатура — короткая строка из стабильных частей, без чисел, адресов, строк исходника и текстов сообщений; считать на backend (так её можно улучшать, не меняя клиент), клиент шлёт «сырые» структурные поля из разделов 2–6.

| Вид | Сигнатура |
|---|---|
| Java | `exception` + первые 3 кадра приложения (`класс.метод`, без строк) после retrace; кадры библиотек и `java.*`/`android.*` пропускать до первого кадра `io.nekohasekai`/`moe.matsuri`/`dev.folki`. Если кадров приложения нет (падение целиком в системе), брать первые 3 как есть |
| Go panic | тип значения паники (`runtime error: ...` — фиксированный текст; для `error`/`string` — только тип) + первые 3 функции (без `/…/` пути каталога и без адресов `+0x…`), пропуская `runtime.` и `panic` |
| нативное | `signal.name` + `code_name` + первый кадр, не из `libc`/`libart`: `module!function` или `module+rel_pc` (если символов нет; привязано к `build_id`) |
| ANR | `anr` + `process` + верхние 3 кадра главного потока (после пропуска `android.os.*` и `Binder`) + `main_state` |
| system_kill | `reason` + `status` + `importance` + `process` |
| unknown_death | `unknown_death` + `process` + версия |

Замечания:
- Раз `-dontobfuscate`, имена методов в клиентском стеке уже настоящие, и сигнатуру по именам можно считать даже без mapping. Но R8 встраивает методы: без retrace в стеке отсутствуют вложенные кадры, и сигнатура может сдвигаться между сборками. Поэтому retrace перед подсчётом (раздел 8), и включать в сигнатуру только кадры, которые не зависят от встраивания, не получится гарантировать — принять небольшое разбиение по сборкам.
- Сигнатуру считать как `SHA-256` короткой строки, но хранить и саму строку: для Панели читаемая сигнатура важнее.
- Версию приложения в сигнатуру не включать; счётчики по версиям — отдельным измерением.

## 8. Что нужно backend для символизации

### Java: R8 mapping

- `mapping.txt` каждого выпуска, ключ — `versionCode` (в выпуске он однозначен) плюс флейвор. Формат: текстовый; в заголовке JSON-метаданные версии `# {"id":"com.android.tools.r8.mapping","version":"1.0"}` (версия 1.0 с R8 3.1.21; 2.0 добавил `rewriteFrame` и `outline`; 2.2 — остаточные сигнатуры) [док: r8.googlesource.com/r8/+/main/doc/retrace.md]. Идентификатор карты R8 (хеш `pg_map_id`, 64 символа в коде R8, `PG_MAP_ID_LENGTH`) помогает привязать карту к dex [вывод по исходнику R8 `ProguardMapSupplier.java`; проверить, что он есть в нашей сборке].
- Карта нужна и для номеров строк, и для встроенных кадров; без неё строки в отчёте — «1, 2, 3…» [док: тикет `keep-r8-mapping-for-releases`, проверено по dex выпуска]. Это уже предложено: класть сжатую карту ассетом выпуска (`Crown-<ver>-mapping.txt.gz`). Для телеметрии нужно дополнить: CI должен ещё и загружать карту на backend (или backend забирает её из ассетов выпуска по тегу), потому что превью выходят по несколько в день и старые превью удаляются.
- Retrace как библиотека: класс `com.android.tools.r8.retrace.Retrace` с `RetraceCommand.builder().setMappingSupplier(...).setStackTrace(List<String>).setRetracedStackTraceConsumer(...)`; также есть CLI `retrace` [док: исходники R8, `retrace/Retrace.java`, `RetraceCommand.java`]. Артефакт: `com.android.tools:r8` на Google Maven (последняя 9.6.0-alpha16); отдельного `com.android.tools:retrace` на Google Maven и Maven Central **нет** (проверено, 404). Это Java-библиотека большого размера.
- Выбор для backend на Rust [вывод]: не тащить JVM. Формат строки mapping простой (`new_start:new_end:ret класс.метод(арг):orig_start:orig_end -> имя`, цепочки для встроенных кадров), а имена у нас не переименованы, поэтому нужны только диапазоны строк и вложенные кадры. Вариант: на CI (где JVM есть) пре-обработать `mapping.txt` через R8 retrace в компактный индекс (класс, метод, диапазон строк → кадры) и грузить его на backend; backend делает поиск по индексу. Строгая альтернатива — запускать `retrace`-CLI дочерним процессом (дорого по памяти).
- Хранить карты: десятки МБ в несжатом виде на выпуск; хранение «пока жив выпуск, который кто-то ещё запускает» (не 90 дней как события).

### Go

- Трассы Go уже содержат имена функций и `файл:строка` из pclntab; карта символов не нужна. С `-trimpath` пути относительные модулю — группировке не мешают.
- Какой версии ядро: слать `THRONE_CORE_REF` (из `nb4a.properties`: `8c91ac4c…`), чтобы связать с исходниками.

### Нативное

- Для каждого `build_id` нужен файл с символами (`libthrone.so` каждой ABI: `arm64-v8a`, `armeabi-v7a`, `x86_64`) — несжатая версия до strip. Сейчас ядро собирается с `-s -w`, и APK содержит strip-версию; значит в CI, который собирает `ThroneCore.aar` (workflow `.github/actions/throne-core`), надо либо убрать `-s` для архивной копии и стрипнуть уже в APK (`objcopy --strip-debug` с сохранением build-id), либо сохранять Go-эквивалент: Go-линкер при `-s` оставляет pclntab, по `rel_pc` функции можно найти через `go tool addr2line`/`debug/gosym` [проверить, что `addr2line` работает без `.symtab`]. Хранить по `build_id` (или `versionCode+ABI`, если build-id нет).
- Для Rust-backend: готовые крейты для чтения ELF/DWARF (`addr2line`, `object`, `symbolic`) [известно из экосистемы; в этом исследовании не проверялось]. Первая версия может обойтись без символизации нативных кадров: группировка идёт по `module+rel_pc+build_id`, символизация — по запросу вручную.
- Разбор tombstone protobuf — на клиенте (Kotlin: `protobuf-javalite` и схема `tombstone.proto`, ~сотни килобайт; либо разбирать узким ручным парсером только нужные поля). Либо слать tombstone целиком и разбирать на backend — но тогда в нём `log_buffers` и память, этого делать нельзя. Значит разбор на клиенте, отправка только полей из раздела 4. Размер в APK — оценить отдельно.

## 9. Ограничения, которые нужно знать

- Все записи `ApplicationExitInfo` читаются только после следующего запуска процесса приложения; если пользователь не открывал приложение и `:bg` не стартовал, события нет. После обновления приложения (`REASON_PACKAGE_UPDATED`) записи старой версии могут остаться — версию приложения брать из события, не из текущей (в `ApplicationExitInfo` её нет; сохранять в `processStateSummary` или в маркере).
- Записей 16 на пакет; при частых падениях (`:bg` в цикле перезапуска) старые вытесняются — читать при каждом старте, не копить.
- Дедупликация: ключ записи — `(pid, timestamp)`; отметка последней отправленной хранится в общих настройках, к ней обращаются оба процесса — гонка записи (см. `AGENTS.md`), поэтому использовать атомарную запись/одну точку (`:bg`), как предлагает `record-background-process-deaths`.
- Событие падения на устройстве может быть опасно для приватности даже без сырого журнала: стеки содержат имена функций, но не данные; `description` и `abort_message` проходят то же редактирование, что и журнал; адреса IP/URL в них не должны остаться.

## 10. Итоговая таблица

| Вид | API 24–29 | API 30+ | Что слать | Сигнатура | Backend |
|---|---|---|---|---|---|
| Java, любой процесс | свой обработчик | свой обработчик + `REASON_CRASH` | класс, causes, ~12 кадров, поток, процесс | класс + 3 кадра приложения | mapping выпуска, retrace |
| Нативное | только «нештатная смерть» | `CRASH_NATIVE`; tombstone с API 31 | сигнал, uptime, ~12 кадров (модуль, `rel_pc`, `build_id`) | сигнал + первый «не libc» кадр | символы `libthrone.so` по `build_id` (сейчас нет: `-s -w`) |
| Паника Go | файл `SetCrashOutput` (если правка ядра) | то же + `EXIT_SELF/2` | тип паники, ~12 функций | тип + 3 функции | не нужно |
| ANR | нет данных | `ANR` + текстовая трасса | верхние кадры главного потока, состояние | 3 кадра + состояние | mapping выпуска |
| Низкая память/система | `onTrimMemory`, маркер | `LOW_MEMORY` / `SIGNALED 9` / `MEMORY_LIMITER` | причина, статус, importance, RSS-корзина | причина+статус+importance | нет |

## 11. Что менять в других тикетах

- Запись событий должна читать причины смерти из `ApplicationExitInfo` при старте любого процесса и держать отметку в одной точке; `record-background-process-deaths` это уже предлагает, но только для журнала — добавить структурную запись в очередь телеметрии.
- Правка ядра (`SetCrashOutput`, опционально корзина памяти в summary) вынесена в зависимость; без неё паники Go видны только как `EXIT_SELF/2`.
- `keep-r8-mapping-for-releases` дополнить: карта должна попадать на backend (ключ — `versionCode`), а не только в ассеты; плюс сохранение несжатых `.so` ядра по `build_id`.
- Формат события нужен с полями `kind`, `process`, `reason`, `status`, `importance`, `frames[]`, `signature_hint`, `build`, `core_ref`; ничего из сообщений исключений и содержимого памяти.

## Источники

- ApplicationExitInfo: https://developer.android.com/reference/android/app/ApplicationExitInfo
- ActivityManager: https://developer.android.com/reference/android/app/ActivityManager (`getHistoricalProcessExitReasons`, `setProcessStateSummary`)
- AOSP `tombstone.proto`: https://android.googlesource.com/platform/system/core/+/refs/heads/main/debuggerd/proto/tombstone.proto
- AOSP, размер истории и ограничение summary: `core/res/res/values/config.xml` (`config_app_exit_info_history_list_size`), `core/java/android/app/ActivityManager.java` (комментарий к `setProcessStateSummary`: до 128 байт)
- Go 1.23: https://go.dev/doc/go1.23 (`debug.SetCrashOutput`); `runtime/debug/stack.go`; `runtime/panic.go` (`fatalpanic`: `exit(2)` и `crash()`); переменные окружения: https://pkg.go.dev/runtime#hdr-Environment_Variables
- gomobile: `internal/mobileinit/mobileinit_android.go` (stderr/stdout в logcat, тег `GoLog`)
- R8: https://r8.googlesource.com/r8/+/main/doc/retrace.md; исходники `Retrace.java`, `RetraceCommand.java`, `ProguardMapSupplier.java`
- AGP/R8 по версиям, номера строк: https://developer.android.com/build/shrink-code
- Ядро Throne на ссылке `THRONE_CORE_REF` (`nb4a.properties`): `core/mobile/*.go` (`recover` только в `CheckConfig`, `routetest`, `scan`), `core/go.mod` (`go 1.27`), `script/build_android.sh` (`-s -w`)
- Локально: `app/src/main/java/io/nekohasekai/sagernet/utils/CrashHandler.kt`, `app/src/simple/java/io/nekohasekai/sagernet/simple/CrashReport.kt`, `openspec/changes/record-background-process-deaths/proposal.md`, `openspec/changes/keep-r8-mapping-for-releases/proposal.md`, `app/proguard-rules.pro`
