# Этап 0: прототип анатомии Клыкастых

**D01 DONE 16.10.2026 на Hytale 0.7.2.** [Контракт rig/слотов/маркеров частей](stage-0-anatomy-decision.md)
и [матрица приёмки](stage-0-acceptance.md) — отдельные документы; команды стенда
собраны здесь. Текущая цель — [0.7.7](hytale-0.7.7.md), клиентская квалификация
патча/новых ассетов ещё требуется.

## Что подготовлено

- Rig и маркеры частей — по [контракту D01](stage-0-anatomy-decision.md);
  перед +Z, опора Y=0, 64 единицы на метр.
- Две головы/два хвоста (по проекту `hytale_character` на объект), общий
  UV-атлас 256×256, серый и оранжевый варианты; оригинальные модели Hytale
  не скопированы в мод.
- Анимации Idle (2 секунды) и Walk (1 секунда), экспорт Hytale Models; Walk
  на месте — не реальное движение NPC.
- Цельная контрольная модель: голова волка + хвост лисицы, те же
  части/rig/текстуры.
- `/genesisprobe` меняет внешность только NPC роли `Genesis_AnatomyProbe` под
  прицелом игрока (до 8 метров); требует `genesis.prototype.anatomy`,
  регистрируется при `-Dgenesis.anatomyProbe=true`. `--move` — `WanderInCircle`
  радиусом 4; без флага — Idle. `--ui` — локализованная страница параметров,
  закрытие Esc.

Исходники: `art/models/AnatomyProbe*/Genesis_*.bbmodel`.
Превью: [корпус с головой волка и хвостом лисицы](../art/models/AnatomyProbe/preview.png).
Экспорт: `Common/NPC/Genesis/AnatomyProbe/`, ModelAsset и роль — в `Server/`.
Это технические формы, не окончательная графика.

## Проверенный контракт API 0.7.0

Локальный Maven `com.hypixel.hytale:Server:0.7.0`, установленный Hytale Models
0.11.0; сервер Launcher побайтово совпадает с этим JAR (revision
`648ebf375a034beabf119d7d790cd11d4f665ff4`). `Assets.zip` — из той же
установки (обновлена 13.10.2026); корневой manifest — имя pack без номера
сборки.

- Части: `ModelAsset.RandomAttachmentSets`, выбор `head/tail` через
  `Model.createScaledModel(asset, scale, ids)`; attachment — по одноимённой
  кости (`isPiece`).
- Окрас: отдельные ModelAsset с разными `Texture`.
- Масштаб: `Model.createScaledModel`, `ModelSystems.UpdateBoundingBox`.
- Сохранение: `PersistentModel.ModelReference` (asset ID, scale, attachment IDs),
  `ModelChange`, `SetRenderedModel`.
- Контроллер: после замены `Role.updateMotionControllers`, как в штатном
  `ActionModelAttachment`.
- UI: `BasicCustomUIPage`, `Player.getPageManager().openCustomPage`, страница
  `Genesis/AnatomyProbe.ui`.

Переключение — в потоке мира через `AbstractPlayerCommand`; сохранение —
штатный `PersistentModel`. Геном и будущие форматы Genesis стенд не
определяет. Игровые подтверждения — [матрица
приёмки](stage-0-acceptance.md); контракт восстановления — [D01](stage-0-anatomy-decision.md).

Для осмотра без повторного применения модели — штатная команда 0.7.2
`/entity dump` на NPC под прицелом; из консоли —
`/entity dump --entity <UUID> --world default` для загруженной сущности.
Копирует/сериализует данные сущности в серверный журнал, внешность не
назначает; синтаксис проверен через справку, поведение — по `EntityDumpCommand`
закреплённого JAR. Сверять UUID и `PersistentModel` до/после загрузки отдельно
от изображения клиента; замена при отсутствии старого NPC не создаётся.

## Как проверить

Запустить сервер из корня проекта:

```sh
./gradlew runServer -PgenesisAnatomyProbe=true \
  -PhytaleAssets="/absolute/path/to/0.7.7/Assets.zip" --console=plain
```

В консоли проверить `/auth status`. Войти клиентом той же сборки на
`127.0.0.1:5520`; при необходимости `/op add <имя подключённого игрока>`.

Из чата игрока:

```text
/npc spawn Genesis_AnatomyProbe
```

Навести прицел на прототип и последовательно выполнить:

```text
/genesisprobe wolf wolf grey 1
/genesisprobe fox wolf grey 1
/genesisprobe fox fox grey 1
/genesisprobe fox fox orange 1
/genesisprobe fox fox orange 1.25
/genesisprobe wolf fox grey 1 --walk
/genesisprobe wolf fox grey 1 --whole --walk
/genesisprobe wolf fox grey 1
/genesisprobe wolf fox orange 1.25 --move
/genesisprobe wolf fox orange 1.25 --ui
```

Сохранять UUID из ответа команды: он должен оставаться тем же. `--whole` —
только контрольная пара `wolf fox`, оба окраса и оба масштаба. `--walk` —
анимация ходьбы **на месте**, без флага — Idle; `--move` — движение через
motion controller, при `--move --walk` приоритет у настоящего движения. Перед
проверкой сохранения остановить NPC.

В роли Idle/Move переключаются извне командой; для сенсора Move —
поддерживаемое `IgnoreMissingSetState: true` (JSON-роль без собственного
перехода в Move, Idle — отдельный State-сенсор); проверено NPC-role builder,
валидацию роли не отключает.

Далее воспроизвести [матрицу приёмки](stage-0-acceptance.md): 16 модульных
сочетаний (2 головы × 2 хвоста × 2 окраса × 2 масштаба), 4 цельных варианта,
второй клиент, выход/вход, фактическая выгрузка, `/stop` и перезапуск; до
проверки восстановления **не выполнять повторно команду настройки**.
`--walk` не входит в сохраняемую внешность.

## Принятый результат

D01 DONE 16.10.2026 на 0.7.2: модульный rig, цельный контроль, смена частей,
окрас/масштаб, сохранение, Walk и поздний наблюдатель приняты на клиенте.
Технические причины (HeadSocket/TailSocket, `NPCEntity.playAnimation`,
Action-слот) — в [D01](stage-0-anatomy-decision.md); матрица и границы — в
[приёмке](stage-0-acceptance.md). Новые family/age bindings и клиент 0.7.7 —
отдельная проверка.
