# Этап 1: пакет v0.8 и совместимость replay

**DONE 15.11.2026** для загрузки/проверок пакета и перехода порядка мутаций.
Общий этап 1 остаётся IN_PROGRESS: игровые resolver-ы и runtime-интеграция ещё нужны.
Сборочная форма v0.8 сохранена.

## Контракт загрузки

`CatalogDocument` и Gradle упаковывают семь текущих JSON в `genesis/catalogs/v0.8/`:
четыре прежних genetic registry, Content Catalog v0.8, Server Config v0.8 и
Gameplay Rules v0.8. Имена genetic registry/их версии 2/2/2 и graph 1 сохранены.
Тест сравнивает каждый ресурс JAR с байтами сборочного пакета.

`materializeGddCatalogs` разворачивает `.source.json`: `$config#/…` берёт поле
из Server Config, `$config-int#/…` сохраняет целочисленную запись совместимого
значения, `$formNotes#/…` берёт общее примечание об эталоне формы. Сборочный
`cueOverride` сохраняет legacy-форму; редактируется только `cueDraw`. Исходники
остаются в `specs/`, развёрнутые JSON — в `build/gdd-catalogs/`. При переходе
на источники все семь JSON совпали побайтово.

`ServerConfig.gameplayRules` — обязательный typed pin: ID/version/file/SHA-256/
authority. `CatalogBundle.gameplayRules` удерживает reference, digest, immutable
исходные байты и типизированные порядок мутаций/TamingRules. Core не получает Gson/Hytale.
Для Rules SHA-256 считается **по исходным байтам**, включая пробелы; это иной
контракт, чем compact/sorted source fingerprints генетических каталогов и JCS GEN1.

До публикации bundle проверяются поддержанные ID/version/GDD version, digest,
ссылки на четыре реестра и GEN1, набор верхних секций, mutation order и mirrors
стартового config: taming, breeding, research tiers, growth, XP, slots, lifecycle.
Числа сравниваются как числа (`1` и `1.0` равны); boolean не является числом.
Прежние проверки генетического контента остаются обязательными.

Это не полный executable schema всех полей Rules: исполняются mutation order и
[чистый taming resolver](stage-1-v08-taming.md); scan/care/role остаются source
для следующих resolver-ов, неподдержанные обязательные алгоритмы не исполняются
по локализованным описаниям.

Операторский `genesis-config.json` по-прежнему полный, строго типизированный,
без автослияния/перезаписи. Файл прежнего формата без `gameplayRules` отклоняется;
оператор должен явно перенести настройки и актуальные pins. Config-only overrides
применяются к будущим операциям, сохраняя прежний snapshot и закреплённые Rules.
Изменение rules pin отклоняется `GAMEPLAY_RELOAD_DENIED`; registry и storage guards
сохранены.

## Порядок мутаций и replay

Новые `genesis:mutation_evaluator@3` и `genesis:breeding_mutation_workflow@3`
применяют §17: magic → physiology → behavior → cosmetic → none. Один draw,
точное бинарное сравнение, пустая категория без повторного броска, выбор по
устойчивому ID и один copy change сохранены. Версии генома, наследования,
selection/RNG и GEN1 не меняются.

Явный legacy-набор evaluator/workflow @2 сохраняет порядок cosmetic → physiology
→ behavior → magic. `BreedingMutationWorkflow.replay` выбирает его только по
точному `Replay.algorithms`; неизвестные/смешанные наборы отклоняются. Версию
нельзя угадывать по текущей конфигурации. Проверены исходные 42 mutation-вектора
и 28 workflow-векторов; новые v3-векторы хранятся отдельно. Генератор
`src/test/python/v2_mutation_vectors.py` по умолчанию воспроизводит v3, `--legacy` — v2.

Поддерживается чистый Replay с удержанными объектами context/request. Сериализация
и долговечное восстановление этих snapshots, архив старых definitions и миграция
store пока не реализованы. Старые геномы не пересчитываются при reload.

## Проверка

`./gradlew verifyDevelopment` PASS 15.11.2026. Дополнительно проверены изменение raw-byte
hash даже пробелом, rehashed неверные версии/order/references/mirrors, неизменяемость
source/order, отказ замены pin при reload, сохранность старого snapshot и границы RNG.

`testGddGameplayReference` входит в `verifyDevelopment`. `packageGddReference`
создаёт воспроизводимый архив в `build/gdd-package/`, `stageGddReference`
готовит документы, развёрнутые JSON и архив в `build/gdd-v0.8/`.

Сервер/клиент не запускались. Далее — квалификация игрового контакта/reset в 0A
и durable сессии/операции 2A; чистый resolver §15 готов.
