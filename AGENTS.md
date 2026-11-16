# Genesis: инструкции для агентов

Применяются ко всему репозиторию. Актуализировано **16.11.2026** по GDD v0.8.

## Проект и границы

- **Genesis**, разработчик **Zirion**, издатель **if-else.dev** — https://if-else.dev.
- Цель: **Hytale Release 0.7.7**, мод `0.1.0-SNAPSHOT`, **Java 25**, Gradle Wrapper.
- Спецификация: [GDD RU v0.8](specs/Genesis_GDD_RU_v0.8.md),
  [EN v0.8](specs/Genesis_GDD_EN_v0.8.md) и **все пять нормативных
  JSON-каталогов**, Server Config и [Gameplay Rules](specs/Genesis_GDD_v0.8_Gameplay_Rules.json)
  из того же каталога (семь JSON); подробные §§13–25/rules приоритетнее кратких разделов; v0.4/v0.5 и прежние контентные draft — история.
  Серверные значения брать из [Server Config](specs/Genesis_GDD_v0.8_Server_Config.json),
  не поддерживать вторую независимую таблицу defaults в документации/коде.
  **Не изменять исходный GDD без прямого поручения пользователя.** Уточнения
  фиксировать в плане/профильных документах, отделяя принятые решения от draft.
- Контракт v0.7: **4 группы × 7 форм = 28**, 12 исходных видов и 112 уникальных
  разрешённых пар. Только внутригрупповое скрещивание; межгрупповое запрещено.
  Историческая форма = объединение корней родителей; генетически проявленная
  форма = реально унаследованные линии. Ни одна из них не является породой игрока.
- Первый игровой срез можно делать на волке/лисице/волколисе, но это порядок
  реализации, **не полная приёмка v0.7**. Старый MVP на 12 локусах больше не контракт.
  Рынок, глобальные Хроники, внешний сайт и трансфер между модами не добавлять
  из старого плана без отдельной задачи. Лицензия и права на ассеты ещё открыты.

## Текущее состояние и ближайшая работа

| Этап | Статус | Результат / зависимость |
| --- | --- | --- |
| Основа | DONE | Java plugin/JAR, asset pack, мирный `Genesis_TestNPC` |
| 0. Анатомия / D01 | DONE 16.10.2026 | Клиентская приёмка, поздний Walk и модульные голова/хвост исправлены |
| 0A. Интеграционные условия / D13 | IN_PROGRESS | Fox/оба Wolf на 0.7.7: active контакт/reset и Frozen restart/unload/load PASS; authority/admission/Before готовы, native источники/версии прав/Player/store TODO |
| 1. Core и правила v0.8 | IN_PROGRESS | Bundle/проверки, GEN1/знания, mutation v3/replay v2 и чистый taming resolver готовы; прочие resolver-ы, права/store, wild, эффекты и API TODO |
| 1V. Дизайн и игровые ассеты | TODO | Согласование → производство → bindings → клиентская приёмка; первый набор до воплощения в 2B |
| 2A. Сохранения | IN_PROGRESS | SQLite lifecycle/auto и typed candidate/session с server restart PASS; resume с новым admission/CAS PASS; knowledge, резервы и ECS reconciliation TODO |
| 2B. Первый игровой срез | TODO | Наблюдение/анализ → приручение взрослых родителей → одна Искра → детёныш |
| 2C. Жизненный цикл | TODO | Уход/рост до следующего поколения, XP, команды, summon/death |
| 2D. Роли, AI и способности | TODO | Семь ролей, реальные параметры/груз/езда/производство и пять заклинаний до приёмки 4 |
| 3. Исследование и обучение | TODO | Три ступени магии, гарантия первого открытия, Полевой путеводитель |
| 4. Полный контент и приёмка v0.8 | TODO | 28 форм, все гены, семь ролей, пять заклинаний, провайдеры и плейтесты |

Реализованы чистый Core v0.7 (геном/HERITAGE, формы, потенциал, мутации,
replay-workflow, wild-кандидаты, выбор пассивов), loader/config, GEN1 и знания/паспорт.
Контракты — в `docs/stage-1-v07-*.md`. Игровые транзакции, права, анализ и store
ещё не подключены. Старый 12-локусный контур, canids_draft@2 и бинарный GEN1
несовместимы с v0.7; frailty/soft/strict не разрешены новым контрактом.

SQLite ledger **DONE 16.11.2026, primitives**: async state+journal+outbox,
CAS revision/activationEpoch, request/proposal dedup, unique NPC binding и BLOB
round-trip; crash до/после commit и отдельный single-JAR smoke PASS. Driver/natives/
licenses встроены; storage schema 1 отдельно от генетики.
[Контракт/ограничения](docs/stage-2a-sqlite-ledger.md).
Typed candidate/session **DONE 16.11.2026**: immutable genome/wild replay с архивом
семи документов, retained Context/State/seed/trust/fear/counters и retryAt, CAS и
один session slot. Три отдельные JVM подтвердили восстановление/продолжение/прерывание
без нового seed; load всегда требует свежего допуска, SUCCEEDED не делает adopt.
[Контракт](docs/stage-2a-candidate-taming-storage.md). Knowledge, остальные records,
миграция, новая попытка после terminal, резервы и ECS consumer/reconciliation ещё TODO.
Resume ACTIVE **DONE 16.11.2026**, внутренний механизм: свежий admission/Before до/после
SQL, runtime epoch и исключительный CAS claim; seed/прогресс сохраняются. Конкурентные
resume/ходы, три отдельные JVM и server restart 0.7.7 с тестовыми правами PASS;
unknown права дают отказ.
[Контракт/границы](docs/stage-2a-taming-resume.md). Native Player/AI/еда не квалифицированы.
Startup/shutdown SQLite **DONE 16.11.2026**: auto/sqlite открываются off tick,
persistent selection/storeId/OS lock и INITIALIZING/READY исключают пустой fallback.
Shutdown закрывает admission и ждёт drain вне WorldThread. Серверный restart 0.7.7
восстановил кандидата/сессию; missing DB дал FAILED без замены.
[Контракт](docs/stage-2a-storage-bootstrap.md). Игровой контакт автоматически не включается.

Переход на **0.7.7 DONE 16.11.2026**: точная dependency/manifest и native JAR pin,
607 JUnit/39 validator/25 reference PASS; серверная загрузка и active контакт/reset
Fox/обоих Wolf перепроверены. [Артефакты/ограничения](docs/hytale-0.7.7.md).
Frozen restart/unload/load Fox/обоих Wolf **DONE 16.11.2026 на 0.7.7**:
реальные section UNLOAD/LOAD и отсутствие активного UUID lookup подтверждены
read-only RefSystem, полный serialized baseline и marker сохранены, удаление marker
проверено чтением с диска после ещё одного restart.
[Протокол/границы](docs/stage-0-v08-lifecycle-077.md). Клиент не повторён;
активные lifecycle/failure/crash/store остаются TODO.

0A/D13: на 0.7.7 для Frozen Fox/Wolf_Black/Wolf_White подтверждены идентичность,
alias-role cycle, marker, штатный restart и естественный UNLOAD/LOAD с равенством
сериализованного baseline. Lab-only восстановление на том же NPC после отказов
add проверено; игровая передача управления ещё не принята. 15.11.2026 активные Fox/Wolf_Black/
Wolf_White прошли ограниченный контакт → обычный reset на том же NPC с сохранностью
текущих данных и отменой двух проверенных каналов эффектов. Фокус — на NPC-якоре,
не на реальном Player; Native Ready не выдан.
[Сценарий/границы](docs/stage-0-v08-active-contact-reset.md).

**Уточнение пользователя 28.10.2026:** во время приручения животное сосредоточено
на игроке. После неудачного завершения/прерывания/ошибки всей попытки достаточно
безопасно запустить исходное обычное поведение того же NPC заново. Точный возврат
старого пути/цели/атаки, внутренних AI timers/очередей не требуется. Осмотр остаётся
read-only; контакт — отдельное явное действие после проверок. При reset сохраняются
текущие здоровье/жив/мёртв, предметы/груз, прогресс, постоянные игровые ограничения
и чужие данные; собственные незавершённые эффекты контакта отменяются.
[Контакт и пробелы спецификации](docs/stage-0-v07-taming-contact.md).

RestorationPolicy contract v2 допускает STANDARD_AI_RESET только для BEHAVIOUR,
включая transient AI execution/таймеры/очереди. Прочие домены требуют сохранности.
Generic REINITIALIZED не доказывает безопасный reset; Native Ready пока не выдан,
bare native store NOT_QUALIFIED. [Контракт v2](docs/stage-0-v07-restoration-contract.md).
NativeAiCheckpoint schema 12/parameter guards и прежние Frozen-проверки остаются
лабораторной диагностикой; полное точное восстановление AI снято с обязательного
пути приручения. Не расширять этот стенд ради восстановления каждого внутреннего
AI-поля вместо продвижения игрового контакта/reset/прав/сохранений.

Доверенный in-memory реестр и pre-contact admission **DONE 16.11.2026**:
publisher capabilities по доменам, freeze/revoke, CAS/epoch, immutable provenance,
async Before/timeout и свежий сбор на world executor. Native actor/hasPermission
collector реализован; полные версии прав/subject не квалифицированы, остаются пустыми.
Положительный runtime источник только diagnostic ADMIN_FIXTURE и свой controller;
внешний backend отсутствует, owner/coverage UNKNOWN. Это отказ, а не свободный NPC.
[Контракт/проверки](docs/stage-0-v08-control-authority.md).
Ближайшее: backend создания/reload wild и внешнего покрытия, полные ревизии,
реальный Player, долговечные права/controller и координация ECS/store; resume lease уже готов. Набор действий/шкал задан в v0.8 §15/Gameplay Rules; чистый resolver готов,
нужны игровая сессия/резерв/права/commit, не повторное согласование набора. Категории корма связать с реальными item ID.
Оставшиеся игровые проверки — [сверка](docs/stage-0-v07-restoration-coverage.md).
Отсутствие компонента не является разрешением. Release сохраняет текущее жизненное
состояние, не старый taming snapshot. Lab-only rebuild не считается готовым игровым
reset автоматически; прочие десять видов недоступны до проверки.
Параллельные направления: игровая политика wild/affinity, машинные эффекты пассивов,
согласование 1V и стабильный Public API. План и D01–D15 —
[docs/implementation-plan.md](docs/implementation-plan.md).

Переход bundle v0.8 **DONE 15.11.2026**: семь JSON в JAR и loader,
immutable Gameplay Rules source + typed pin/order, проверка raw-byte хеша,
registry references и config mirrors. Mutation evaluator/workflow v3 использует
порядок §17; явный replay v2 сохраняет прежние расчёты. Taming resolver по §15 также готов: [контракт](docs/stage-1-v08-taming.md),
1512 независимых векторов. Прочие игровые rules ещё не исполняются. [Контракт](docs/stage-1-v08-package.md).

Последняя проверка **16.11.2026, Hytale 0.7.7**: `verifyDevelopment` PASS — **670 JUnit /
39 Python валидатора / 25 reference**, без ошибок/пропусков. Reference-пакет/ZIP
генерируется в `build/`, specs не меняются. Это не приёмка игры v0.8.
Исправленный HORN_FORM разрешён Бегунам/Тяжеловесам; исходный bundle принимается,
повторное исключение Бегунов отклоняется. Подробнее — [сверка](docs/gdd-v0.7-reconciliation.md).

## Генетика и контент v0.7

- Единственная стартовая генетическая модель: `geneSchema=2`,
  `expressionRules=2`, `morphologySet=2`; отдельно `hybridGraph=1` и транспорт `GEN1`.
  Поддержки генетической v1 и провайдера её миграции нет. Старые прототипные
  определения/коды не объявлять совместимыми и не переосмысливать под теми же ID.
- 23 общих гена + семейные + три диплоидных `HERITAGE_1..3`: **26 пар** у
  Клыкастых, **27** у Бегунов/Тяжеловесов, **28** у Крылатых. HERITAGE не мутирует.
  Наследовать по одной случайной копии от каждого родителя для каждого гена.
- База статов — взвешенные показатели **исходных видов** по шести HERITAGE-копиям;
  затем `clamp(1 + ΣpercentDelta, 0.75, 1.35)`, flatDelta, минимум и HALF_UP.
  Скорость — до 0,01 блока/с, остальные шесть показателей — целые.
  Табличные статы гибридов — примеры, не база расчёта. Возраст/роль/обучение/
  состояние/экипировка применяются после генетического потенциала.
- 21 мутация; не более одного нового события на успешное потомство. Категории:
  5% косметика, 4,5% физиология, 2,5% поведение, магия 6/12/22% по исследованию.
  При направленном mastery первое магическое открытие игрока в группе — не позже
  7 подходящих успешных рождений, по точным условиям каталога. Это отдельная
  гарантия v0.7, не разрешение перебрасывать обычное наследование. Мини-игра меняет
  только успех/cooldown. Дополнительных штрафов/запретов за инбридинг нет;
  родословная сохраняется, её доли не заменяют HERITAGE.
- Искра — будущий питомец с фиксированным геномом, не живой NPC и не валюта:
  одна при успехе, слоты Колыбели 16/48, рассеивание без материального возврата,
  неизвестные признаки по умолчанию KEEP, воплощение ровно один раз.
- Новый полный код: `GEN1.BASE64URL_NO_PADDING(UTF8(RFC8785_CANONICAL_JSON)).CRC32_HEX8`.
  Точные ID/версии/SHA-256 реестров обязательны. Публичный паспорт не раскрывает
  скрытые гены; полный код по умолчанию `after_analysis`. Код не даёт права
  бесплатного спавна и не хранит XP/владельца/груз/жизненное состояние.

## Дизайн и рост: актуальные требования

- Модели, текстуры и анимации должны соответствовать art guidelines Hytale
  и быть **как минимум на уровне ванильных**; начальная форма имеет тот же порог качества.
- Прежние концепты, включая progression study v3, и обе художественные попытки
  волка забракованы и удалены. Нового принятого дизайна нет; не восстанавливать
  старый образ как утверждённый. Технический стенд этапа 0 сохранён.
- v0.7 заменяет правило 18.10 о росте от XP: **возраст и уровень независимы**.
  Детёныш — статичная модель около 15 мин; молодая особь — мобильный NPC 45 мин;
  взрослый — роли/разведение/бой; ветеран — мастерство, не старость, adult rig.
  Рост зависит от времени/благополучия/ухода, оффлайн до 240 мин; XP его не ускоряет.
  Уровни 1–30; взрослый уровня 1 допустим. Бонус ухода только на будущее время.
- Геном при росте/обучении не переписывается; опыт не наследуется. Селекция
  новых поколений остаётся второй осью вариативности. Различать скрытое
  носительство и отложенное проявление уже заложенного признака.
- Подходящие ванильные элементы допустимы в начальных формах, авторские
  особенности развиваются вместе с особью. Совместимость частей и анимаций обязательна.
- Семь ролей; два активных ролевых слота, умения на 12/20/28 уровнях. Врождённая
  магия — максимум одна способность из ARCANA + ELEMENT, с возрастным/учебным
  допуском; ролевые умения не наследуются. Follow/Stay/ReturnHome не срываются
  случайно из-за слабой привязанности. Полевой путеводитель — пропускаемый и
  возобновляемый, без бесплатных питомцев и раскрытия скрытых данных.
- Действующее [художественное ТЗ](docs/canid-art-direction.md); подробности
  референсов — [аудит ванильных ассетов](docs/canid-vanilla-reference-audit.json).

## Архитектура и ADR-001

- Первый добровольный осмотр создаёт отдельный `WildCandidateRecord` с фиксированным
  геномом без изменения ванильного NPC. Успешное приручение присоединяет Genesis
  к **тому же** существу после проверки прав/безопасного перехода управления.
  Не создавать копию исходного животного. Непроверенные Role ID/rig/анимации или
  отсутствующий ванильный вид делают его недоступным; каталог не доказывает поддержку.
- Истина — постоянная запись Genesis, NPC — представление: один `creatureId`,
  уникальные Искры/`operationId`, CAS по `revision`, `activationEpoch`, журнал
  операций, durable outbox и reconciliation. ECS и store не одна транзакция.
  Провайдеры: `auto`, `hytale_native`, `sqlite`, `postgresql`; auto выбирает
  проверенный native, иначе SQLite. При сбое не переключаться на пустой store;
  миграция явная, с backup. Равные гарантии целостности обязательны для каждого.
- Dismiss не смерть; summon возвращает того же питомца, активное представление
  одно. По умолчанию summon в бою запрещён, после боя 10 с; проверка до commit
  и до активации. Смерть: `instant` по умолчанию, `revival_station`, `permadeath`.
  Возрождение бесплатно, без Искр/зарядов; `maxRevives=null` без лимита, `0`
  запрещает, положительное число — квота. Считать один раз при успешном
  восстановлении; отзыв квоту не тратит. Геном/XP/навыки/привязанность/груз сохраняются.
- Один JAR допустим: чистое Java-ядро → immutable/versioned Public API → Hytale.
  Core не импортирует Hytale/сторонние моды; основной адаптер не зависит от модов.
  Genesis автономен, обязательные механики работают без внешних интеграций.
- У NPC один `primaryControllerId`; owner и provenance отдельны. Изменять только
  своё состояние. Контакт с ванильным NPC — явное действие игрока; чужих питомцев
  не перехватывать, неизвестное происхождение при риске конфликта даёт отказ.
- Namespaced ID и версии, registry freeze, immutable snapshots; запрет подмены
  зарегистрированных определений/генетических правил без разрешения и миграции.
  Генотип не перебрасывать ради визуализации; обязательная неподдержанная форма даёт отказ.
- `Before*` проверки до расхода/commit; ошибка/таймаут — отказ без расхода.
  `After*` — immutable результат после commit. Повтор запроса не создаёт второе
  потомство/события; ошибка listener не откатывает рождение и не повторяет RNG.
- Неизвестные расширения сохранять побайтово как opaque с ID/версией;
  зависимые операции отклонять. Fallback — только явно необязательная косметика.
  Checksum не доказывает provenance; admin/import исключены из первооткрытий по умолчанию.
- Ограничения прежнего ADR-001 сохраняются, если не противоречат v0.7:
  `respectExternalOwnership=true`, `allowAutomaticTakeover=false`,
  `allowExplicitTransfer=false`, `conflicts.policy=deny`,
  `genesisCode.missingExtensions=reject`. Отказ локален операции; отключение
  интеграций сохраняет базовый цикл. AI/модель/rig/hitbox/инвентарь имеют согласованный
  источник истины; атрибуты по namespaced source ID применяются идемпотентно,
  чужие компоненты/баффы сохраняются. Проверить поддержанный API по D13.

## Разработка и проверка

- Статусы плана: TODO / IN_PROGRESS / BLOCKED / DONE. Обновлять текущий этап,
  ближайший шаг и решения с последствиями для генетики, сохранений и форматов.
  Для DONE нужны дата и свидетельства; успешная сборка не заменяет клиента.
  В Git хранить текущий итог, контракт, ограничения и способ проверки.
  Не дописывать хронологию сеансов, промежуточные счётчики тестов, UUID fixture,
  стенограммы debugger или повторяющиеся отчёты. Подробные локальные заметки —
  в игнорируемом `docs/.local/`, логи/дампы/миры — в `run/`.
  При изменении состояния переписывать итог, а не добавлять очередной дневник.
- `GenesisPlugin` держать небольшим: регистрация в `setup()`, действия после
  старта в `start()`, освобождение ресурсов в `shutdown()`; игровая логика вне конструктора.
- Использовать регистры плагина, `getLogger()`, `getDataDirectory()` и локализацию.
  Мир/ECS изменять в положенном контексте потока мира; проверять async-контракт
  событий, не блокировать tick диском, сетью или ожиданием futures.
- API/JSON/команды GDD — проектные контракты. Проверять реальные возможности по
  JAR/ассетам целевой версии и клиенту; сначала официальные источники/артефакт,
  затем сообщество. При обновлении заново сверять API и сборки клиента/сервера.
- Манифест в корне JAR, `ServerVersion: =0.7.7`, `IncludesAssetPack: true`.
  Не расширять диапазон без проверки; не добавлять выдуманные поля манифеста.
  Hytale dependency — compileOnly; сервер, Assets.zip, credentials, миры и логи
  не включать в Git/JAR. `run/` — отдельный игнорируемый каталог.
- После Java/Gradle/manifest — сборка и содержательные тесты; после ассетов —
  проверка упаковки, серверной загрузки и клиента. Число тестов не мера арт-качества.

## Пути и инструменты

- Group `dev.ifelse.zirion`, package `dev.ifelse.zirion.genesis`,
  plugin ID `dev.ifelse:Genesis`; версии — `gradle.properties`.
- Java — `src/main/java/`, тесты — `src/test/`, шаблон manifest — `src/main/resources/manifest.json`.
  Hytale JSON — `src/main/resources/Server/`, визуал — `src/main/resources/Common/`.
- ID Hytale-ассетов `Genesis_*` и логические `genesis:*` — разные контракты;
  работающие asset ID не переименовывать механически.
- Blockbench-исходники — `art/models/<Name>/Genesis_<Name>.bbmodel`, экспорты —
  `Common/NPC/Genesis/<Name>/`. В JAR только игровые ресурсы. Один объект с общей
  иерархией/клипами — один проект. [Инструкции моделей](art/models/README.md).
- Перед моделированием через MCP получить `get_capabilities`, проверить
  `hytale_character`; список инструментов обновлять после смены проекта/режима.
  Native Hytale codecs; attachment-root/сокеты и клипы — по принятому D01.
  `hytale_validate_model` проверяет только число узлов/размеры PNG, клиент обязателен.
- Использовать JDK 25 (без preview) и Wrapper. На этой машине рабочий JDK:
  `~/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home`; имя Homebrew
  `openjdk@25` ранее указывало на JDK 26 — проверять версию. Машинные пути не коммитить в Gradle.

```sh
./gradlew build verifyPluginJar
./gradlew test
./gradlew stagePlugin
./gradlew testGddCatalogValidator
./gradlew verifyGddCatalogs
./gradlew verifyDevelopment
./gradlew runServer -PhytaleAssets="/absolute/path/to/Assets.zip" --console=plain
```

Задачи GDD (`testGddCatalogValidator`, `verifyGddCatalogs`, `testGddGameplayReference`)
требуют Python 3.10+ и запускаются отдельно от обычного build;
интерпретатор можно задать через `-PpythonExecutable=/path/to/python3`.
Проверка каталогов не содержит исключений для известных ошибок; V07-01 исправлен в источнике.

`runServer`: каталог `run/`, default `127.0.0.1:5520`, сетевой bind через
`-PhytaleBind=0.0.0.0:5520`, стенд через `-PgenesisAnatomyProbe=true`,
read-only диагностика NPC `/genesiscompat` через `-PgenesisCompatibilityProbe=true`
(permission `genesis.prototype.compatibility`),
отдельный изменяющий консольный стенд `/genesisroleprobe` — только с
`-PgenesisCompatibilityRoleProbe=true` и явными `-PgenesisCompatibilityWorldId=...`
и `-PgenesisCompatibilityEntityId=...`; [guards/команды](docs/stage-0-v07-role-marker-probe.md).
debug через `--debug-jvm` (5005, ждёт debugger). Ассеты и сервер одной сборки.
Локальные ассеты: `~/Library/Application Support/Hytale/install/release/package/game/latest/Assets.zip`.
После запуска проверить `/auth status`. Задач `setupHytaleDev`, `updatePluginManifest`,
`hytaleJvmDoctor` здесь нет. Другие команды и запуск — [README](README.md).

## Где искать подробности

- Этап 0: [принятый D01](docs/stage-0-anatomy-decision.md),
  [матрица приёмки](docs/stage-0-acceptance.md), [API/стенд](docs/stage-0-anatomy.md).
- [D13: совместимость](docs/stage-0-compatibility.md), [текущая 0.7.7](docs/hytale-0.7.7.md),
  [история 0.7.4](docs/hytale-0.7.4.md),
  [история перехода на 0.7.2](docs/hytale-0.7.2.md).
- [0A v0.7: UUID/lifecycle/native store, инвентарь и read-only probe](docs/stage-0-v07-api-audit.md).
- [0A: другая AI Role и собственный marker/snapshot](docs/stage-0-v07-role-marker-probe.md).
- Core: [генетика](docs/stage-1-genetics.md), [resolver'ы](docs/stage-1-resolvers.md),
  [мутации](docs/stage-1-mutations.md), [родство](docs/stage-1-lineage.md),
  [GEN1](docs/stage-1-genesis-code.md), [seed/workflow](docs/stage-1-breeding-workflow.md).
- Новый Core v0.7: [геном/HERITAGE/наследование v2](docs/stage-1-v07-genome.md),
  [Java-loader/config/snapshots](docs/stage-1-v07-runtime-config.md),
  [граф/историческая и генетически проявленная форма](docs/stage-1-v07-forms.md),
  [генетический потенциал/состояния](docs/stage-1-v07-phenotype.md),
  [workflow до мутаций/replay](docs/stage-1-v07-breeding-workflow.md),
  [мутации/гарантия/полный генетический workflow](docs/stage-1-v07-mutations.md),
  [дикие кандидаты/явная политика частот](docs/stage-1-v07-wild-candidates.md),
  [выбор signature passive по геному/роли](docs/stage-1-v07-signature-passives.md),
  [новый GEN1 codec/схема v2](docs/stage-1-v07-genesis-code.md),
  [знания/публичный паспорт/доступ к GEN1](docs/stage-1-v07-knowledge.md),
  [dev-валидатор каталогов](docs/stage-1-v07-catalog-validation.md).
- Контент: [draft v1](docs/stage-1-canid-content.md),
  [кандидат v2](docs/stage-1-canid-breeding-content.md); оба исторические, не схема v0.7.
- Нормативные JSON и карта расхождений с кодом — [сверка v0.7](docs/gdd-v0.7-reconciliation.md).
- Текущий статус — здесь и в [плане](docs/implementation-plan.md);
  художественная приёмка — по актуальному ТЗ. Устаревшие итоги заменять,
  подробную хронологию не накапливать в Git.
