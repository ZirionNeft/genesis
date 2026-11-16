# 0A: выбранная ветка InstructionRandomized

**Проверено 27.10.2026 на 0.7.4. 0A IN_PROGRESS, D13 OPEN.**
[NativeRandomizedState](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeRandomizedState.java)
входит в общий лабораторный [checkpoint schema **12**](stage-0-v07-binding-context.md).

## Контракт

- Сохраняются `current/timeout`, resetOnStateChange, диапазон ExecuteFor,
  порядок веток, их declared/effective веса и все пути/aliases инструкций.
  Current хранится как индекс **holder в native weighted map**, не Java reference.
  Разные holders одной общей инструкции сохраняют отдельные индексы.
- Restore выбирает существующий holder целевой карты без вызовов execute/reset/
  clearOnce/get(random). Неизвестный holder, изменённые веса/диапазон/reset/
  привязки и некорректная память дают отказ. `current=null` не обнуляет timeout.
  Native singleton map имеет effective weight 1 независимо от declared weight.
- Карты/ветки не переписываются. Все **десять preflight** завершаются до записи;
  прежние схемы 1–11 отклоняются. Exact JAR pin, scope и предел 2 MiB сохраняются.
  Внутренние bounds: 1024 владельца/ветки на узел, 4096 путей/веток всего.
  Это ограничения лаборатории, не новые defaults GDD.
- Чужие/неизвестные инструкции отклоняются до вызова их методов обхода.
  Сохраняется текущий выбор; будущий поток ThreadLocalRandom не фиксируется,
  прошедшее время не компенсируется. Ready и игровой допуск не выданы.

## Проверка и границы

10 JUnit-тестов проверяют payload, native WeightedMap, aliases, диапазоны,
immutable/closed/bounded данные и поздний отказ без изменения Timer.
Instruction требует настоящий NPCPlugin; его подмена в JUnit не используется.

Изолированный `randomized_check` строит отдельные native инструкции с отвергающими
SensorTimer и без действий. После restore native execute сохраняет выбранную
вторую ветку, timeout идёт 3.5 → 3.25; holder принадлежит целевой карте.
Проверены native clearOnce/reset flag, три отказа изменённых bindings и empty/
singleton map. Debugger подтвердил продолжение; selected AI/ECS fixture неизменны.

На Frozen Fox/обоих волках восстановлены 4/6/6 синтетических выборов вместе со
всем selected snapshot после обычного возврата и обоих прежних отказов add.
NPC/UUID и serialized baseline сохранены; marker/fixture удалены, lab JVM
остановлены, debugger очищен. Подробные протоколы остаются локально в `run/`.

Открыты прочая память инструкций (`continueAfter/parentTreeModeStep`, combat),
controller/steering/цели/подписки/внешние эффекты, полные binding pins, время,
не-Frozen acceptance и durable coordinator. Естественный игровой AI не принят.
