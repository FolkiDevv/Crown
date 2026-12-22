# Crown: сборка и выпуск

Crown — форк ThroneForAndroid со своим идентификатором `dev.folki.crown` и своим ключом подписи. Ставится рядом с оригинальным Throne и обновляется из релизов этого репозитория.

## Где что задано

- `fork.properties` — идентификатор, версия (`VERSION_NAME`), репозиторий обновлений, файл истории изменений, имя APK, ядро (`CROWN_CORE_REPOSITORY`, `CROWN_CORE_REF`, см. «Ядро»).
- `nb4a.properties` — как в upstream: версия Throne, на которой основана сборка. Его `THRONE_CORE_REF` — ядро upstream, Crown его не собирает. Не редактировать.
- `CROWN_CHANGELOG.md` — заметки к релизам, разделы `#### <версия>`, новые сверху.
- `app/src/oss/res/` — название приложения (Crown / Корона) и значки Crown: значок приложения (`mipmap-anydpi-v26/ic_launcher.xml` со слоями `drawable/crown_launcher_*.xml`, для Android 7 — `mipmap-*dpi/ic_launcher.png`), значок плитки быстрых настроек и строки состояния (`drawable/ic_throne_tile.xml`), баннер Android TV (`drawable-xhdpi/tv_banner.png`). Ресурсы с именами из `src/main` переопределяют их для сборки, файлы upstream не меняются.

`versionCode` вычисляется из версии: `((MAJOR·100 + MINOR)·100 + PATCH)·1000 + N`, где N = 999 у релиза и 1..998 у preview.

## Ядро

`ThroneCore.aar` и схема sing-box собираются из `core/` репозитория [FolkiDevv/CrownDesktop](https://github.com/FolkiDevv/CrownDesktop): ядро у десктопа и Android общее (ADR 0002 там). Коммит закреплён в `fork.properties`:

```properties
CROWN_CORE_REPOSITORY=FolkiDevv/CrownDesktop
CROWN_CORE_REF=<полный хэш коммита>
```

Сборка запускает `script/build_android.sh` этого коммита. Он сам накладывает патчи sing-box из `core-patches/` CrownDesktop и падает, если патч не наложился. Своих патчей ядра в Crown нет. Собирают ядро `.github/actions/throne-core` (CI и выпуск, кеш по коммиту), `buildScript/fdroid/prebuild.sh` (F-Droid) и `.agents/skills/throne-swarm/kit/build.sh` (локальная сборка). Действие CI проверяет, что в AAR и в схеме есть опция `restore_selected` из патча `0003`.

Исправление ядра, патч sing-box или слияние ядра Throne делаются pull request'ом в CrownDesktop. Чтобы Crown их получил, поднимите `CROWN_CORE_REF` до коммита с ними: лучше до коммита `dev` с зелёным CI. В About и в телеметрии ядро показано этим коммитом (`BuildConfig.THRONE_CORE_REF`, имя поля как в upstream).

## Ветки и выпуск

| Ветка | Что в ней | Как туда попадают |
|---|---|---|
| `develop` | текущая разработка, ветка по умолчанию | pull request из веток фич (`feature/…`, `t3/…` и т. п.) |
| `main` | то, что выпущено | pull request из `develop` (выпуск) или из `hotfix/…` |

- **Фича**: ветка от `develop` → pull request в `develop`. Прогоняется CI (тесты и debug-сборка), ничего не публикуется.
- **Что CI пропускает** (`buildScript/ci_plan.sh`): сборку pull request'а, который не меняет ничего, что читают приложение и тесты (документация, скиллы, настройки ревью), и повторную сборку после merge, если точно такой же код уже прошёл CI в pull request'е. Проверка при этом зелёная, причина — в шаге Plan.
- **Выпуск**: pull request `develop` → `main`. После merge workflow **Release** собирает и публикует сборку. Проверка **Release plan** в этом pull request заранее пишет, что именно выйдет.
- **Hotfix**: ветка `hotfix/…` от `main` → pull request в `main` (тоже публикует сборку), затем `main` сливается обратно в `develop`.

В `main` нельзя слить pull request из другой ветки: Release plan падает и просит перенацелить его на `develop`.

### Что публикует merge в main

Канал задаёт `fork.properties`:

```properties
VERSION_NAME=1.0.0
RELEASE=preview
```

- `RELEASE=preview` — следующий preview `v<VERSION_NAME>-pre.<N>`: N на единицу больше последнего опубликованного preview этой версии. Его получают приложения с включённым «Разрешить обновления до beta-версий». Хранятся 3 последних preview.
- `RELEASE=stable` — стабильный релиз `v<VERSION_NAME>`, его получают все. Перед ним добавьте раздел `#### <VERSION_NAME>` в `CROWN_CHANGELOG.md`, иначе в заметки попадёт список коммитов.

Обычный цикл:

1. В `develop` копятся фичи, каждый выпуск `develop` → `main` даёт `1.0.0-pre.12`, `1.0.0-pre.13`, …
2. Перед стабильной версией pull request в `develop` ставит `RELEASE=stable` и раздел changelog, затем выпуск `develop` → `main` публикует `v1.0.0`.
3. Сразу после этого pull request в `develop` поднимает `VERSION_NAME=1.0.1` и возвращает `RELEASE=preview`. Пока этого нет, Release plan в pull request'ах в `develop` предупреждает, а в `main` — падает: preview уже выпущенной версии или повтор релиза опубликовать нельзя.

Постоянные ссылки на APK (в релизах файлы называются `Crown-<abi>.apk` без версии, `<abi>` — `arm64-v8a`, `armeabi-v7a` или `x86_64`):

- последний стабильный релиз: `https://github.com/FolkiDevv/Crown/releases/latest/download/Crown-arm64-v8a.apk`. Заработает после первого `RELEASE=stable`: «latest» у GitHub — только стабильный релиз;
- последний preview: `https://github.com/FolkiDevv/Crown/releases/download/preview/Crown-arm64-v8a.apk`. Pre-release `preview` пересоздаётся каждым preview и не входит в три хранимых; встроенное обновление его не видит.

Release plan также падает, если `versionCode` новой сборки не выше уже опубликованных (например, `VERSION_NAME` понизили). Workflow сам ничего не коммитит. Если публикация упала, перезапустите его или запустите **Release** вручную на `main`. Ручной запуск на другой ветке ничего не делает: подписанные сборки — только из `main`.

### Настройки репозитория

- Ветка по умолчанию — `develop` (Settings → General), чтобы новые pull request'ы и `git clone` смотрели на неё.
- Защита веток (Settings → Branches/Rules): обе ветки только через pull request с зелёным CI («Unit tests and debug build», «Release plan») и одобрением CodeRabbit. CodeRabbit проверяет pull request'ы в обе ветки (`.coderabbit.yaml`).

## Секреты выпуска

Секретов уровня репозитория нет: их получил бы любой workflow из любой ветки. Секреты лежат в двух окружениях (Settings → Environments), и у обоих в «Deployment branches and tags» разрешена только ветка `main`. Workflow из другой ветки их не получит, даже если сам назовёт окружение.

| Окружение | Секреты | Кто получает |
|---|---|---|
| `release` | `SIGNING_*` (ключ подписи) | job `release`, и только шаг Gradle (входы `signing-*` действия `android-build`) |
| `telemetry` | `TELEMETRY_UPLOAD_TOKEN` | job `telemetry-upload`, и только шаг загрузки; он не делит runner со сборкой и ключом подписи |

### Ключ подписи

Секреты окружения `release`:

| Секрет | Значение |
|---|---|
| `SIGNING_KEYSTORE_B64` | keystore в base64 (`base64 -w0 crown.keystore`) |
| `SIGNING_STORE_PASSWORD` | пароль keystore |
| `SIGNING_KEY_ALIAS` | alias ключа (`keytool -list -keystore crown.keystore`, первое поле строки `PrivateKeyEntry`) |
| `SIGNING_KEY_PASSWORD` | пароль ключа (если пуст — берётся пароль keystore) |

Без секретов workflow Release падает. Сменить ключ после первой установки нельзя: Android не примет обновление с другой подписью, и встроенный механизм обновления тоже его отклонит. Храните keystore и пароли в резервной копии.

### Телеметрия

Телеметрия (`openspec/changes/add-proactive-telemetry`) встраивается в сборку значениями, которые и так извлекаемы из APK, поэтому это не секреты, а переменные окружения `release` (Settings → Environments → release → Environment variables); job `telemetry-upload` получает адрес из выхода job `release`. Workflow Release передаёт их шагу сборки переменными окружения с теми же именами; при локальной сборке их задают так же или свойствами Gradle. Секрет здесь один — токен загрузки, он в окружении `telemetry`.

| Имя | Где | Свойство Gradle | Значение |
|---|---|---|---|
| `CROWN_TELEMETRY_URL` | переменная `release` | `crown.telemetry.url` | адрес Backend телеметрии: `https://host` или `https://host:port`, без пути. Адрес не с `https://` — сборка падает |
| `CROWN_TELEMETRY_DOMAINS` | переменная `release` | `crown.telemetry.domains` | хосты Своей подписки через запятую, каждый — хэшем `sha256("crown-domain:" + хост)` в hex (см. ниже). Считается только точный хост: поддомены не входят, `*.` — ошибка сборки |
| `CROWN_TELEMETRY_KEYS` | переменная `release` | `crown.telemetry.keys` | до двух открытых ключей Ed25519 через запятую, каждый `kid:<32 байта в base64url>` |
| `TELEMETRY_UPLOAD_TOKEN` | секрет окружения `telemetry` | — | токен загрузки из CI (`Authorization: Bearer`), тот же, что у backend; строка без пробелов. В приложение не попадает |

**Хэши хостов Своей подписки.** В APK и в переменной хосты не лежат открытым текстом: сборка кладёт в `BuildConfig` только хэши, а приложение сравнивает с ними хэш хоста из URL подписки. Хэш одного хоста (нижний регистр, без точки в конце, IDN — в punycode, IPv6 — без скобок, в сжатой форме, как `::1`):

```sh
printf 'crown-domain:%s' sub.example.com | sha256sum
```

В `CROWN_TELEMETRY_DOMAINS` кладут эти 64-символьные хэши через запятую. Сборка принимает и хост открытым текстом (удобно для локальной сборки): она сама его проверит и захэширует, в APK он всё равно попадёт только хэшем. Хэш не скрывает хост от того, кто уже его подозревает: такую догадку можно проверить, посчитав хэш. Он лишь не даёт прочитать список из APK или из настроек репозитория.

**Сборка без телеметрии** — пустой `CROWN_TELEMETRY_URL` (переменная не задана или пуста): приложение ведёт себя как без телеметрии, домены и ключи не используются. Так собираются CI pull request'ов (`ci.yml` их не передаёт) и локальные сборки без этих переменных.

### Карта R8 и символы ядра на backend

Выпуск из `main` сразу после публикации (отдельный job `telemetry-upload`, файлы берёт из опубликованного релиза) загружает на backend карту R8 (`PUT /v1/upload/mapping/{versionCode}`) и индекс функций `libthrone.so` каждого ABI (`tools/gosymindex`, `PUT /v1/upload/symbols/{build_id}`, только если `HEAD` ответил, что его там нет). Скрипт — `buildScript/telemetry_upload.sh`. Не раньше публикации: карта сборки, которая потом не вышла, заняла бы её versionCode на backend. Нет `CROWN_TELEMETRY_URL` или `TELEMETRY_UPLOAD_TOKEN` — в запуске предупреждение. Backend недоступен или ответил не 2xx — job и запуск красные, но выпуск к этому моменту уже опубликован: «Re-run failed jobs» повторит только загрузку. Пропущенную карту можно загрузить вручную в Панели («Служебное» → «Выпуски»).

## Стек падения выпуска

R8 переписывает номера строк выпускной сборки, а встроенные (inline) кадры видны только по карте. Карта каждого выпуска сохраняется: ассет `Crown-<версия>-mapping.txt.gz` (например `Crown-1.0.0-pre.12-mapping.txt.gz`) и artifact запуска `Crown-<тег>-mapping` на 90 дней.

Перевести присланный стек в строки исходника тега:

```
gh release download v1.0.0-pre.12 --pattern '*-mapping.txt.gz'
gunzip Crown-1.0.0-pre.12-mapping.txt.gz
retrace Crown-1.0.0-pre.12-mapping.txt stacktrace.txt
```

`retrace` — из Android SDK (`cmdline-tools/latest/bin/retrace`) или R8.

## Ссылки crown://

Crown открывается нажатием на ссылку `crown://` в браузере или другом приложении; её же можно вставить из буфера обмена или отсканировать QR-кодом. «Поделиться» текстом в Crown нельзя (как и в upstream).

| Ссылка | Что делает |
|---|---|
| `crown://addsub?url=<URL>&name=<имя>` | добавить подписку; URL можно не кодировать: он берётся как есть, со своими `?`, `&` и `%XX`, до `&name=` или конца ссылки (без `#`) |
| `crown://addsub/<URL>` или `crown://addsub/<URL>#<имя>` | то же, URL целиком (с `?` и `&`) после `addsub/` |
| `crown://install-config?url=<URL>&name=<имя>` | то же в написании clash |
| `crown://addsub/<base64 строки "URL#имя">` | как `throne://addsub/…` |
| `crown://add/…`, `crown://route/…`, `crown://remoteroute/…` | как одноимённые `throne://` |

В тексте из нескольких строк (список ссылок из буфера обмена) каждая строка `crown://` переписывается отдельно, как список `throne://add/…`.

Remnawave (Subpage Builder): кнопка `subscriptionLink` со ссылкой `crown://addsub?url={{SUBSCRIPTION_LINK}}&name=My%20VPN` или `crown://addsub/{{SUBSCRIPTION_LINK}}`. Оба интерфейса сначала спрашивают «Добавить подписку?» с адресом сайта подписки: страница не может добавить подписку без согласия пользователя. Вставка из буфера обмена и QR-код добавляют без вопроса, как и раньше.

## Управление VPN из других приложений

Чужое приложение не может включить, выключить или переключить VPN: activity ярлыков не экспортированы, автозапуск реагирует только на системную загрузку. Для автоматизаций (Tasker и т. п.) есть переключатель «Разрешить управление VPN другим приложениям» (classic — «Настройки › Основные», simple — расширенный режим; по умолчанию выключен, в резервную копию не попадает). Пока он включён, broadcast с явным пакетом приложения:

| Action | Что делает |
|---|---|
| `<пакет>.action.CONNECT` | подключить; с extra `profile` (id сервера: long, int или строка) — выбрать этот сервер (при работающем VPN — переключиться на него) |
| `<пакет>.action.DISCONNECT` | отключить |
| `<пакет>.action.TOGGLE` | как ярлык «Переключить»: отключить или подключить; с `profile` другого сервера — переключиться |

`<пакет>` — `dev.folki.crown` (debug: `dev.folki.crown.debug`), получатель `io.nekohasekai.sagernet.simple.control.ExternalControlReceiver`. Несуществующий или нечисловой `profile` ничего не меняет. Без выданного ранее разрешения на VPN подключение не начинается: диалог согласия из фона не показать.

## Слияние upstream

Как обычная фича: ветка от `develop`, merge upstream в неё, pull request в `develop`.

```
git fetch upstream main
git switch -c upstream-sync origin/develop
git merge upstream/main
uv run tools/diagnostics/upstream_touch_points.py
```

Скрипт проверяет, что файлы upstream изменены только в разрешённых местах (`TOUCH_POINTS`, `FORK_IDENTITY_POINTS`).
