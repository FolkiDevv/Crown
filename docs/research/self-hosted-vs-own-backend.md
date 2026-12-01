# Готовые self-hosted системы против своего backend на Rust

Тикет FolkiDevv/Crown#57 (карта #56). Дата: 2026-12-01. Только факты; дизайна здесь нет.

Обозначения: «+» подтверждено источником; «–» в источнике нет или подтверждено отсутствие; «?» не удалось подтвердить (не значит «нет»).

## Кандидаты × критерии

| Критерий | GlitchTip | Bugsink | Sentry self-hosted | ACRA + Acrarium | Aptabase | Countly CE | OTel Collector + OpenObserve | SigNoz |
|---|---|---|---|---|---|---|---|---|
| RAM (реальные цифры) | 512 МБ рекомендовано, 256 МБ минимум all-in-one; нужен PostgreSQL, Valkey опционален [1] | ~512 МБ, PostgreSQL или SQLite [2][10] | 16 ГБ RAM + 16 ГБ swap минимум, 4 CPU [4] | JVM `-Xmx250m` + MySQL на машине 1 ГБ, старт ~250 с [5] | цифры нет; ClickHouse + Postgres + app, лимитов в compose нет [6] | 2 ГБ минимум для теста, 4 ГБ для трафика (MongoDB) [7] | официальной цифры нет [8] | 4 ГБ на Docker (ClickHouse + Keeper + Postgres) [9] |
| Помещается в ≤512 МБ вместе с хранилищем | да, впритык [1] | да, впритык [2] | нет [4] | нет [5] | нет (ClickHouse) [6] | нет [7] | ? | нет [9] |
| IP клиента не хранится | ? (в доке не описано) [1] | ? (настройки только про чтение `X-Real-IP`/`X-Forwarded-For`) [10] | на клиенте `{{auto}}` отключается опцией SDK [11]; серверная настройка не проверена | ? | ? | ? | ? | ? |
| Простой HTTP без тяжёлого SDK | Sentry-протокол (envelope); без SDK пришлось бы собирать envelope вручную | то же [2] | то же | формат отчёта ACRA, отправитель `acra-http` [12] | HTTP-приём событий | свои SDK/HTTP API | OTLP/HTTP | OTLP |
| Деобфускация R8 (mapping из CI) | – CLI умеет только sourcemaps и debug-files (dSYM, PDB, ELF) [13] | – в коде репозитория нет, открыт issue про Java/Gradle [14] | + Gradle-плагин/sentry-cli, UUID в манифесте [15] | + «Proguard» в README Acrarium [16]; способ загрузки не описан | – | ? | – | – |
| Нативные стеки | + debug-files upload [13] | экспериментально: minidump за `FEATURE_MINIDUMPS` [17] | + | – | – | ? | – | – |
| Паники Go | + Go SDK в списке [18] | + Sentry-протокол | + | – (ACRA только Android) | – | – | только как лог/трейс, без группировки | то же |
| Произвольные события + агрегаты во времени (замеры по типу сети/оператору) | – (ошибки и uptime) | – | не для этого | статистика отчётов [16], не произвольные события | + события и агрегаты | + события, сегменты [19] | + SQL по логам/метрикам [26] | + запросы по логам/метрикам |
| Конфиг конкретному устройству с доставкой при опросе | – | – | – | – | – | «Remote Config» в README [19]; адресация по устройству не проверена | – | – |
| Вход Панели по заголовкам прокси (Pangolin) | – (OIDC/соцвходы) | – (`SINGLE_USER`, регистрация) [10] | ? | – (свои пользователи) [20] | – (свои пользователи, `AUTH_SECRET`) [6] | – | OIDC/SSO [21]; header не найден | SSO; header не найден |
| Лицензия | MIT [22] | PolyForm Shield 1.0.0 (не OSI) [23] | FSL, через 2 года Apache-2.0 [4] | Apache-2.0 [24] | AGPL-3.0 [25] | AGPL-3.0 с изменённым §7 [19] | AGPL-3.0 [26] | MIT + закрытая `ee/` [27] |
| Активность | активно [22] | коммиты 2026-12-01 [3] | коммиты 2026-12-01 | ACRA: релиз 5.14.2 (2026-10-01); Acrarium v2.0.0 (2026-11-02) [24] | коммиты 2026-11-30 [25] | коммиты 2026-12-01 | коммиты 2026-12-01 | коммиты 2026-12-01 |

## Выводы

1. **В 512 МБ укладываются только GlitchTip и Bugsink** (оба на Sentry-протоколе). Sentry, SigNoz, Countly, Aptabase (ClickHouse) тяжелее на порядок.
2. **Деобфускацию R8 из mapping закрывают Sentry (не помещается в бюджет) и Acrarium** (только Android-краши ACRA, JVM + MySQL, без Go и native). GlitchTip и Bugsink её, судя по CLI и коду, не умеют.
3. **Ни один кандидат не закрывает:**
   - конфигурацию, адресованную устройству, с доставкой при опросе (подписи Ed25519, привязка к HWID, защита от повтора): нужен свой код в любом случае;
   - произвольные события и агрегаты по типу сети и оператору вместе с группировкой падений: краш-трекеры не делают аналитику, аналитика не группирует падения;
   - вход Панели по заголовкам Pangolin: у приёмников trusted-header не найден (Pangolin заголовки Remote-User/Remote-Email отдаёт [28], но для SSO состав заголовков в версиях доков расходится); нужен прокси-слой или своя панель;
   - документально подтверждённое нехранение IP: подтверждено только клиентское отключение `{{auto}}` в Sentry SDK [11].
4. Связка из двух систем (GlitchTip или Bugsink для падений + отдельная аналитика) не снимает пункт 3, добавляет вторую систему и противоречит «одна система» из карты. Выигрыш один: готовая группировка Java/Go/native без R8.
5. Итог: готовой системы без костылей, закрывающей критерии карты, не найдено. Группировка падений второй системы не стоит: R8 в GlitchTip/Bugsink всё равно не закрыт.

## Не проверено

Ячейки «?»: IP-политика серверов, RAM OpenObserve, mapping и адресация Remote Config у Countly, header-auth у Sentry. Для вывода по пункту 3 это не критично.

## Источники

1. GlitchTip, установка: https://glitchtip.com/documentation/install
2. Bugsink README: https://raw.githubusercontent.com/bugsink/bugsink/main/README.md
3. Репозиторий Bugsink: https://github.com/bugsink/bugsink
4. Sentry self-hosted, требования и FSL: https://develop.sentry.dev/self-hosted/
5. Acrarium on small servers: https://github.com/F43nd1r/acra-backend/wiki/Acrarium-on-small-servers
6. Aptabase self-hosting: https://github.com/aptabase/self-hosting , https://raw.githubusercontent.com/aptabase/self-hosting/main/docker-compose.yml
7. Countly, System Requirements: https://support.countly.com/hc/en-us/articles/360037316931-System-Requirements
8. OpenObserve getting started (цифр нет): https://openobserve.ai/docs/getting-started/
9. SigNoz, Docker: https://signoz.io/docs/install/docker/
10. Bugsink settings: https://www.bugsink.com/docs/settings/ ; «~512 МБ» также в README GlitchTip-backend: https://gitlab.com/glitchtip/glitchtip-backend
11. Sentry Android, сбор данных: https://docs.sentry.io/platforms/android/data-management/data-collected/
12. ACRA: https://github.com/ACRA/acra
13. GlitchTip CLI: https://glitchtip.com/documentation/cli
14. Bugsink issue #64: https://github.com/bugsink/bugsink/issues/64
15. Sentry Android, ProGuard: https://docs.sentry.io/platforms/android/enhance-errors/proguard/
16. Acrarium README: https://github.com/F43nd1r/Acrarium
17. Bugsink CHANGELOG: https://github.com/bugsink/bugsink/blob/main/CHANGELOG.md
18. GlitchTip SDK: https://glitchtip.com/sdkdocs
19. Countly README и лицензия: https://github.com/Countly/countly-server
20. Acrarium, Optional features: https://github.com/F43nd1r/acra-backend/wiki/Optional-features
21. OpenObserve issue #233: https://github.com/openobserve/openobserve/issues/233
22. GlitchTip (лицензия MIT): https://gitlab.com/glitchtip/glitchtip-backend
23. Bugsink LICENSE: https://github.com/bugsink/bugsink/blob/main/LICENSE
24. Acrarium и ACRA релизы: https://github.com/F43nd1r/Acrarium/releases , https://github.com/ACRA/acra/releases
25. Aptabase: https://github.com/aptabase/aptabase
26. OpenObserve: https://github.com/openobserve/openobserve
27. SigNoz LICENSE: https://github.com/SigNoz/signoz/blob/main/LICENSE
28. Pangolin, Forwarded Headers: https://docs.pangolin.net/manage/access-control/forwarded-headers
