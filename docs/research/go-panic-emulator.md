# Паника Go и символы ядра: проверка на эмуляторе

Проверка для тикета FolkiDevv/Crown#76 (карта #56) выводов исследования «Падения, которые CrashHandler не видит» (#60,
ветка `research/uncaught-crashes`), помеченных «проверить».

Стенд: AVD Android 17 (API 37, x86_64, user build), отладочная сборка Crown с ядром `THRONE_CORE_REF=8c91ac4c` и
пробой; ядро собрано тем же `script/build_android.sh` (`-trimpath -ldflags "-s -w …"`), Go 1.27.3 (в CI — 1.27.4).
Выпускная сборка — `app:assembleOssRelease` (R8, подпись) коммита `9d89deee` с обычным ядром.

Проба — только в этой ветке, не сливать: `tools/probe/go-panic/` (патч ядра `probe_panic.go`, сборка ядра
`build-core.sh`, символизатор `gosymelf`, разбор protobuf `pbdump.py`) и отладочный приёмник в `:bg`
`app/src/debug/…/GoPanicProbeReceiver.kt`.

## Коротко

- **Паника Go — не `EXIT_SELF`/2, а `CRASH_NATIVE` (5), status 6 (SIGABRT), с tombstone.** `EXIT_SELF`/2 дают
  только `fatal error:` рантайма (throw: `concurrent map writes`, `out of memory`, `unlock of unlocked mutex`…).
- **Процесс приложения Android для Go — «setuid-подобный» (AT_SECURE), рантайм ставит `GOTRACEBACK=none`.** Поэтому
  паника печатает одну строку `panic: …` без стека, throw — одну строку `fatal error: …`.
- **В logcat ничего не обрезается.** Рантайм Go сам пишет свой фатальный вывод в logd (тег `Go`) синхронно, построчно,
  до смерти процесса: 18 262 строки (645 КБ) дошли до logcat байт в байт. stderr (fd 2) процесса — `/dev/null`.
- **GNU build-id есть** у `libthrone.so` всех трёх ABI, в APK `.so` байт в байт как в AAR, tombstone несёт этот build-id.
- **Кадры Go символизируются по `.gopclntab` без `.symtab`**, но `go tool addr2line` на этом `.so` ошибается (сдвиг
  базы 0x80); точный результат даёт база из `runtime.moduledata.text` (`gosymelf`).
- **Tombstone паники Go бесполезен для группировки:** в нём один кадр `runtime.raise`, нет журнала и abort message.

## 1. Паника Go и `ApplicationExitInfo`

| Что сделала проба в `:bg` | `reason` | `status` | trace (API 31+) | В logcat (тег `Go`) |
|---|---|---|---|---|
| `panic("…")` в горутине | 5 `CRASH_NATIVE` | 6 | tombstone, ~340 КБ | `panic: crown probe: deliberate panic` |
| `panic` в вызове gomobile на потоке Java | 5 | 6 | tombstone | то же |
| nil-разыменование (runtime error) | 5 | 6 | tombstone | `panic: runtime error: invalid memory address or nil pointer dereference` и `[signal SIGSEGV: … addr=0x0 pc=0x77c56c60b979]` |
| `fatal error` рантайма (`sync: unlock of unlocked mutex`) | 1 `EXIT_SELF` | 2 | нет | `fatal error: sync: unlock of unlocked mutex` |
| `kill -SEGV` извне | 5 | 11 | tombstone | ничего |

Почему так (исходники Go 1.27, `runtime/runtime1.go` `setTraceback`, `runtime/panic.go` `fatalpanic`/`fatalthrow`,
`runtime/security_unix.go`):

- `libthrone.so` — библиотека (`islibrary`), и рантайм всегда добавляет к уровню трассировки флаг `crash`: «when C
  owns the process, simply exit'ing … is surprising … abort instead». Паника заканчивается `crash()` → SIGABRT →
  debuggerd. Исследование #60 этого не учло.
- Процесс приложения получает AT_SECURE (переход SELinux от zygote). Рантайм в «secure mode» заменяет `GOTRACEBACK` на
  `none` (проба видит `os.Getenv("GOTRACEBACK") == "none"`, хотя в `/proc/<pid>/environ` переменной нет), а
  `fatalthrow` и `fatalsignal` сразу делают `exit(2)`, не печатая стек и не вызывая `crash()`.
- `debug.SetTraceback("all")` поднимает уровень и для паники даёт полный стек (в logcat и в файл `SetCrashOutput`).
  Для throw не помогает: проверка secure mode стоит раньше. Файл `SetCrashOutput` при throw остаётся пустым.
- Одна запись (прочитанная сразу после смерти через `dumpsys`) показала `status=0`; все записи, прочитанные позже из
  приложения, — `status=6`. Статус дописывается, когда zygote сообщает сигнал.

Признаки для клиента без правки ядра: `CRASH_NATIVE` с единственным кадром `runtime.raise` в `libthrone.so` — паника Go;
`EXIT_SELF` со `status=2` у `:bg` — `fatal error` рантайма (приложение само с кодом 2 не выходит).

## 2. GNU build-id у `libthrone.so`

- AAR ядра `8c91ac4c` (как в CI): `.note.gnu.build-id` (NT_GNU_BUILD_ID, SHA-1, 20 байт) у `arm64-v8a`,
  `armeabi-v7a`, `x86_64`; рядом `.note.go.buildid`, `.go.buildinfo`, `.gopclntab`. `.symtab` и DWARF нет.
- Выпускной APK (`assembleOssRelease`): `lib/x86_64/libthrone.so` байт в байт как в AAR (build-id
  `55fca3a9…`), AGP его не пересобирает и не стрипает. Лежит в APK сжатым (`useLegacyPackaging`), на устройстве
  распакован в `/data/app/…/lib/x86_64/`. Отладочный APK — так же.
- В tombstone кадр несёт этот build-id (`BacktraceFrame.build_id`), в `memory_mappings` — путь, адрес и смещение.
- Значит, ключ символов — build-id (или `versionCode` + ABI), а «файл символов» — тот же `.so`, что в APK.

## 3. Символизация кадров Go без `.symtab`

- Сам рантайм печатает имена и `файл:строка` из `.gopclntab` (проба с `SetTraceback("all")`:
  `ThroneCore/mobile.probeDeep(…)` / `ThroneCore/mobile/probe_panic.go:85 +0x4f`), но только если уровень трассировки
  поднят (раздел 1).
- `go version -m libthrone.so` работает: версия Go и все модули с версиями. `go tool nm` — «no symbol section».
  `llvm-symbolizer` из NDK — `??`.
- `go tool addr2line` даёт имена, но со сдвигом: без символов он берёт за базу начало секции `.text`, а код Go
  (`runtime.text`) в этой библиотеке начинается на 0x80 дальше (внешняя линковка, впереди код C); Go 1.27 больше не
  пишет `textStart` в заголовок pclntab. Пример: вызывающий `ProbeSymbols` определился как `proxymobile__QueryScan`.
- `gosymelf` берёт базу из `runtime.moduledata.text` (через RELATIVE-релокации) и даёт точный результат: все 9 PC,
  которые рантайм сам назвал (`runtime.Callers`), совпали по функции и строке; `rel_pc` из tombstone →
  `runtime.raise`; `pc=` из строки `[signal SIGSEGV …]` минус база `libthrone.so` из `memory_mappings` tombstone →
  `ThroneCore/mobile.probeDeep probe_panic.go:88` — точная строка разыменования.
- Ограничение простого поиска по pclntab: для встроенных (inlined) функций имя внешнее, а `файл:строка` — внутренней.
- Нативный размотчик debuggerd на кадрах Go останавливается: в tombstone паники ровно один кадр (`runtime.raise`, и для
  горутины, и для потока Java). Стек паники в tombstone не попадает.

## 4. Хвост трассы в logcat

- Предпосылка #60 неверна: в форке `sagernet/gomobile` v0.1.13 нет `mobileinit_android.go`, stderr в logcat никто
  не перенаправляет; fd 0/1/2 процесса `:bg` — `/dev/null`. Вывод через `os.Stderr`/`fmt.Fprint(os.Stderr)` теряется.
- Фатальный вывод рантайм пишет сам (`runtime/write_err_android.go`): сокет logd, тег `Go`, приоритет E, один
  `write` на строку, синхронно, до `crash()`/`exit`. Строка длиннее ~1 КБ делится на несколько записей, а не режется.
- Замер: `traceback=all`, 3000 горутин, глубина 150 — 18 262 строки, 645 КБ; logcat совпал с файлом `SetCrashOutput`
  байт в байт (`diff` пуст). Глубокий стек рантайм сам сокращает: `...52 frames elided...` (печатает 100 кадров).
- Предел — только кольцо logd (здесь main 2 МиБ; на устройствах бывает 256 КиБ): большой отчёт может вытеснить
  свои же первые строки; паника без поднятого уровня — 1–2 строки.
- После перезапуска `:bg` читает свои строки `Go` и `libc` умершего pid через `logcat -d` (свой uid, без
  разрешений) и сопоставляет по `pid` с `ApplicationExitInfo` — если кольцо ещё не перезаписано.
- В tombstone журнала нет (поле `log_buffers` отсутствует на этом user build Android 17), abort message нет.

## Что это меняет

**«События стабильности»**

- Паника Go видна без правки ядра: `CRASH_NATIVE`/6 с единственным кадром `runtime.raise` в `libthrone.so` →
  `kind=go_panic`; `EXIT_SELF`/2 у `:bg` → `kind=go_fatal`. Классифицировать на клиенте, а не слать tombstone.
- Текст: строка `panic: …`/`fatal error: …` из logcat того же pid при следующем старте `:bg` (лучшее усилие). Слать
  класс: `fatal error:` — фиксированный текст рантайма; `panic: runtime error: …` — фиксированный; произвольное
  значение `panic(...)` — только признак «своё значение» или усечённый текст после чистки, по решению тикета.
- Стек: без правки ядра стека нет нигде. Правка ядра нужна другая: `debug.SetTraceback("single")` (или `"all"`) при
  `Setup` — тогда стек паники идёт в logcat сам; `SetCrashOutput` в файл добавляет только защиту от перезаписи кольца
  logd. Для `fatal error` стека не будет и с правкой.
- Предложение `record-background-process-deaths` («первые несколько КБ `getTraceInputStream()`») для нативных падений
  не годится: на API 31+ это protobuf ~340 КБ (с памятью и картами), его надо разбирать на клиенте в белый список полей.

**«Группировка падений и маппинг R8»**

- Tombstone паники Go группировать по верхнему кадру нельзя: у всех паник один кадр `runtime.raise`. Сигнатура
  `go_panic` — класс значения + функции из стека (если ядро поднимает уровень трассировки) или, без стека, — класс
  значения + функция из `pc=` для runtime error.
- Символы Go: хранить на backend тот же `libthrone.so` выпуска по build-id и ABI (несжатая копия до strip не нужна —
  её нет и в CI, а pclntab в стрипнутом файле достаточно). Символизатор должен брать базу из `moduledata.text`, а не
  из `.text` (как `go tool addr2line`).
- Нативные кадры не из Go (libc, ART) по-прежнему требуют своих символов — это вне ядра.
