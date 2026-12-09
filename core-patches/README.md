# Патчи ядра

Изменения ядра, которые Crown собирает до того, как их примет upstream.

- `throne/*.patch` — к `throneproj/Throne` на `THRONE_CORE_REF` из `nb4a.properties`.
- `sing-box/*.patch` — к той версии `throneproj/sing-box`, на которую `core/go.mod` Throne заменяет sing-box (`replace`). Сборка скачивает эту версию, накладывает патчи и заменяет sing-box на патченную копию.

Патчи накладывает `apply.sh` по порядку имён во всех сборках ядра: `.github/actions/throne-core`, `buildScript/fdroid/prebuild.sh`, `.claude/skills/throne-swarm/kit/build.sh`. Если патч не наложился, сборка падает и называет его. Хэш `core-patches/**` входит в ключ кеша ядра.

Патч делается `git format-patch` из клона нужного репозитория на той же версии. Когда upstream примет изменение и Crown перейдёт на эту версию ядра, патч удаляется.

| Патч | Зачем | Upstream |
|---|---|---|
| `sing-box/0001-autoselector-failover.patch` | Автовыбор после провала выбранного сервера переходит только на сервер, ответивший после этого, а не по цепочке мёртвых (#110) | ещё не предложен |
| `sing-box/0002-autoselector-connectivity-timeout.patch` | Прямая проверка сети (`connectivity_url`) ждёт не меньше прежних 5 с, даже когда срок проверки серверов (`timeout`) короче: короткий срок не превращает медленную, но рабочую сеть в «сеть упала» (#124) | ещё не предложен |
