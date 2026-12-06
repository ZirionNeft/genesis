# 0A / D13: идентичность NPC, смена роли и native store

Дата: **25.10.2026**. **0A IN_PROGRESS, D13 OPEN.** Статический аудит
закреплённого артефакта/ассетов, два codec-теста и подготовка read-only стенда;
принятие NPC, безопасная передача управления и долговечность store ещё не
приняты, D01 не переоткрывается. Позднее 25.10 выполнены живой запуск 0.7.2 и
переход/запуск 0.7.4 (архив `docs/.local/`); классы и массив species совпали
на 0.7.4. Текущая цель — [0.7.7](hytale-0.7.7.md): затронутые классы не
изменились, новый инвентарь/серверные свидетельства и клиентские TODO — в
документе перехода.

Общая оговорка: сигнатуры/байткод и codec-тесты доказывают только сами себя —
статический вывод не доказывает поведение в игре (загрузку/проигрывание asset,
save/load/restart живого NPC, клонирование, ownership, dispatch path). Живой
сервер/клиент в этом пакете не запускались.

## Источники и воспроизведение

Maven `com.hypixel.hytale:Server:0.7.2` и установленный HytaleServer.jar имеют
одинаковый SHA-256 `23f71f03763422ce7c04df191db49cd0e7d87d43b12baad75c43fdc202410aff`,
revision `d769dc3d57881261a62858e1394f0e4de9a21eca`; Assets.zip — 3 942 760 463
байта из того же локального release-пакета (полный хеш здесь не назначался,
хеши выбранных файлов — в отчёте). Сигнатуры/байткод прочитаны `javap -p -c`
(javap 27); проект и тесты — **JDK 25** без preview, машинные пути в Gradle не
добавлялись. Воспроизведение инвентаря:

```sh
python3 tools/audit_hytale_v07_assets.py \
  --assets /absolute/path/to/Assets.zip \
  --server-jar /absolute/path/to/HytaleServer.jar \
  --expected-server-version 0.7.2 \
  --output docs/stage-0-v07-vanilla-inventory.json
```

[Скрипт](../tools/audit_hytale_v07_assets.py) читает входы и пишет только явно
выбранный отчёт; это dev-инвентарь, не runtime allowlist и не интерпретатор
NPC DSL. [JSON-отчёт](stage-0-v07-vanilla-inventory.json): 12 видов /
16 кандидатов ролей, пути и SHA-256 role/model/texture ресурсов,
непосредственно объявленные клипы; parent/inherited animations не
разворачиваются, пустые списки дочернего файла не означают отсутствие анимаций.

## Матрица исходных видов

Все строки — runtime eligibility **UNVERIFIED**, виды не включены для
приручения. Начальный возраст Genesis у принятого ванильного NPC —
**UNDECIDED**; существование отдельного Foal/Calf/Piglet ассета не является
возрастным датчиком.

| Исходный вид | Найденные кандидаты Role ID | Непосредственный vanilla TameRoleChange |
| --- | --- | --- |
| wolf | Wolf_Black, Wolf_White | — |
| fox | Fox | — |
| hyena | Hyena | — |
| horse | Horse | Tamed_Horse |
| deer | Deer_Doe, Deer_Stag | — |
| antelope | Antelope | — |
| bison | Bison | Tamed_Bison |
| boar | Boar | Tamed_Boar |
| mosshorn | Mosshorn, Mosshorn_Plain | Tamed_Mosshorn / Tamed_Mosshorn_Plain |
| raven | Raven | — |
| owl | Owl_Brown, Owl_Snow | — |
| hawk | Hawk | — |

Прочерк — TameRoleChange не задан в этих файлах. Параметры роли вычисляются
и наследуются: Wolf_Black задаёт Appearance параметром, Deer_Stag — model ID
**Model_Deer_Stag**, Wolf_White/Owl_Snow/Mosshorn_Plain — parent model, у
Deer_Stag часть clips локальна. Механическое равенство species/role/model ID
ошибочно. Наличие Tamed_* не разрешает перехват уже приручённого существа.
Идентификация rig/креплений, наследованных моделей/клипов и происхождения
живого NPC — отдельная проверка.

## Постоянный ключ и ECS

- `UUIDComponent.CODEC` сохраняет поле `UUID` через `Codec.UUID_BINARY`;
  `EntityModule.setup()` регистрирует компонент под сохраняемым ID `UUID`,
  `getUuid()` — чтение; кандидат на постоянную идентичность, не сетевой ID.
  afterDecode при отсутствии поля генерирует новый version-3 UUID; в
  диагностике запрещены ensure/add/randomUUID для восполнения отсутствующего ID.
- `WorldConfig` хранит UUID; `World.getWorldConfig().getUuid()` — вторая часть
  ключа. `EntityStore.getRefFromUUID(uuid)` ищет активный Ref; Ref/index/
  networkId — не постоянный ключ. Перенос/копирование мира и привязку
  provider/store определить в 2A.
- `Store.isInThread()/assertThread()`, `World.execute(Runnable)`;
  `AbstractPlayerCommand.executeAsync()` передаёт callback через World как
  Executor; защищённый `execute(...store,player,playerRef,world)` — путь
  технического осмотра в потоке мира без disk/network/future wait.

Тесты `HytaleIdentityCodecTest` подтвердили binary UUID roundtrip и генерацию
разных новых UUID при двух decode пустого документа.

## Смена роли меняет представление ECS

В `RoleChangeSystem.tick()` байткод: `Store.removeEntity(ref, UNLOAD)`
(offset 65) — Holder с прежним NPCEntity, очистка role и компонентов
(messaging, timers, evaluator, value store, repulsion), смена role metadata;
затем `Store.addEntity(holder, LOAD)` (offset 258) — новый Ref. Тот же Holder
используется повторно, не клонируется; сохранность UUID/своих компонентов и
единственность активного представления требуют runtime-проверки, прежний Ref
после перехода не сохраняется.

Реакция Genesis обязана сверяться с постоянной записью/операцией, а не выдавать
новый геном или награду по одному AddReason; прямой `NPCEntity.setRole*` — не
принятый takeover API.

Позднее 25.10 живой прогон Fox → Fox подтвердил этот путь, прежний UUID,
невалидность старого Ref и равенство сериализованного снимка; цикл chunk
UNLOAD → LOAD проверен отдельно (стеки EntitySection/ChunkUnloadingSystem) —
архив `docs/.local/stage-0-v07-lifecycle-probe.md`. Переход на другую
роль/полный rollback и принятие Genesis — TODO.

`NPCEntity.isReserved/isReservedBy` — reservations, не доказательство owner или
primaryController другого мода; найденный DeployableOwnerComponent относится к
deployables и не объявляется общим NPC ownership API. Контроллер неизвестного
NPC остаётся UNKNOWN, право Genesis на изменение из отсутствия маркера не
следует.

## Native storage пока не прошёл требования Genesis

`IResourceStorage` — отдельные `load/save/remove` с CompletableFuture;
транзакции нескольких записей или CAS/revision в исследованном интерфейсе нет.
Стандартный DiskResourceStorageProvider:

- при отсутствии codec возвращает новый resource при load и completed future
  без записи при save;
- в `lambda$load$0` ловит **IOException** из readAttributes как «файл не
  найден» → createResource (пустой файл тоже); после readSyncWithBak при
  null-результате — createResource;
- save сериализует ресурс до вызова BsonUtil.writeDocument; весь метод нельзя
  считать неблокирующим только по типу CompletableFuture;
- BsonUtil.writeDocumentSync пишет временный JSON, закрывает BufferedWriter и
  вызывает FileUtil.atomicMove; это не подтверждённая crash-safe транзакция
  Genesis, проверка durable flush/журнала/outbox ещё отсутствует.

**Вывод для 2A:** прямой адаптер над этим API пока NOT_QUALIFIED для
`hytale_native`/выбора native в auto. Нужны отдельные гарантии fail-closed,
идентичности store, CAS, atomic journal/outbox, crash recovery и durability.
Это оценка исследованного пути, не запрет будущего полноценного native provider.
При первой инициализации auto выбирает SQLite, если проверенного native нет,
как уже требует GDD; переключение на пустой store при сбое существующего
запрещено. Провайдеры в коде ещё не реализованы, config не менялся.

## Read-only стенд и следующий прогон

[CompatibilityProbeCommand](../src/main/java/dev/ifelse/zirion/genesis/prototype/CompatibilityProbeCommand.java)
регистрируется только при `genesis.compatibilityProbe=true`:

```sh
./gradlew runServer -PgenesisCompatibilityProbe=true \
  -PhytaleAssets="/absolute/path/to/Assets.zip" --console=plain
```

`/genesiscompat` требует `genesis.prototype.compatibility`, наводку на NPC до
8 блоков и существующие UUID мира/существа; выводит world/entity UUID, UUID
lookup, role ID, persistent model ID, reservation flag и класс ECS resource
storage. Владение/контроллер/допуск явно UNVERIFIED; не создаёт
WildCandidateRecord/геном, не копирует сущность, не меняет компоненты/модель/AI,
не вызывает save — не игровой анализ v0.7. После первого клиентского прогона
результаты/отказы пишутся в plugin logger. Пины переходов и границы свидетельств
собраны в [отчёте по версиям](hytale-0.7.7.md).

Контролируемые live-сценарии на Wolf_Black/White и Fox — [стенд видов](stage-0-v07-species-probes.md);
права взаимодействий/analysis и боевые/инвентарные API — до соответствующих
этапов. PlayerInteractEvent имеет targetRef и cancellation, в игровую логику
не подключён.

## Модификаторы EntityStatMap (из аудита D13 15.10)

`server.core.modules.entitystats.EntityStatMap`: `getModifier(int, String)`,
`putModifier(int, String, Modifier)`, `removeModifier(int, String)`;
`EntityStatValue` хранит `Map<String, Modifier>`, поле `Modifiers` входит в CODEC.
`putModifier` заменяет запись по ключу, `removeModifier` удаляет только этот
ключ — один фиксированный `genesis:*` ключ не создаёт несколько записей в map.
`ModifierTarget` — MIN/MAX; `StaticModifier` поддерживает additive/multiplicative
расчёт; `computeModifiers` пересчитывает пределы и ограничивает текущее значение
ими. Доставка обновлений, reload и сохранность чужого вклада в runtime не
проверены; этот API не объявляется готовым модификатором любых статов.
`AddReason`: SPAWN/LOAD; `RemoveReason`: REMOVE/UNLOAD/BUILDER_TOOLS_UNDO.
Полный аудит D13 от 15.10 (0.7.2) — архив `docs/.local/stage-0-compatibility.md`.

## Проверки

25.10.2026: `build verifyPluginJar testGddCatalogValidator verifyGddCatalogs`
BUILD SUCCESSFUL. **342 JUnit-теста выполнены**, 0 failures/errors/skipped;
34 Python-теста PASS, нормативные каталоги valid=true. Ядро не получило Hytale
imports; entry point добавляет только opt-in регистрацию команды.
