# 0A: инвентарь полей фактического графа инструкций

Read-only инвентарь annotated-графа на 0.7.4. Проверен 27.10.2026;
это схема объявлений полей, не checkpoint или полная квалификация.

## Что добавлено

Read-only [NativeInstructionInventory](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeInstructionInventory.java)
и консольное действие лаборатории `ai_inventory`. Сохраняются main/interaction/
death/transition пути, число уникальных объектов каждого конкретного класса и
все его instance fields по всей цепочке наследования. Общий объект считается
один раз, все его пути остаются в отчёте. Синтетические transition wrappers
лаборатории исключены из числа native-объектов. Static fields не включаются;
synthetic instance fields намеренно остаются как возможные зависимости.

Схема поля содержит declaring class, name, declared type и категорию:

- `WRITABLE_SLOT`: поле без final, включая конфигурацию и служебные ссылки.
- `FINAL_VALUE`: final primitive/enum/String; значения ещё требуют definition pins.
- `FINAL_REFERENCE`: final-ссылка, которая может вести к изменяемому объекту.

Только уже реализованные ActionBase.triggered/active и SensorBase.triggered
помечаются `SELECTED_BASE_FLAG`. Всё остальное — `UNREVIEWED`: это консервативный
список для разбора, а не утверждение, что каждое поле является новой runtime-памятью
или требует отдельного codec. Например, Timer memory уже обслуживается отдельным
codec, но ссылка инструкции на него требует проверки binding. Native ActionTimer
содержит также изменяемые по объявлению параметры, а не только счётчики.

Чтение не обращается к значениям закрытых полей, не вызывает canExecute,
hasCompletedRun, matches, activate/deactivate и не запускает действия. Reflection
используется только для схемы класса, без setAccessible/записи или обхода heap.
Каждый класс и superclass до Object должны происходить из exact серверного JAR
с прежним SHA-256 `23fad4c8d42b73b4139540bbae26ca0b8a43388f1e07e7b423d616e81834fa79`.
Foreign implementations отклоняются до обхода их дочерних компонентов.
Сохраняются bounds общего обхода: 4096 посещений/128 глубины; дополнительно
256 concrete types, 32 уровня наследования, 256 declared fields на класс и
512 inherited instance fields на concrete type. Это schema report, не checkpoint.
Отчёт всегда содержит `CompleteRestoration=false` и не выдаёт Ready.

Действие доступно только после prepare на активной source-role fixture с прежними
console/world/sentinel/Frozen/operation/marker/NPC-identity guards. До и после
чтения сравниваются весь выбранный AI-снимок и сериализованные ECS-компоненты.
Отчёт выводится в лабораторный server log с world-scoped entity/operation;
файловый IO инвентаризатор в tick не делает. Отдельных игровых команд нет.

## Наблюдения и приоритет восстановления

Native-декомпиляция exact JAR подтвердила:

1. `Instruction.actions` и `ActionSequence.actions` — скрытые объекты ActionList.
   Annotated API отдаёт **действия**, но не сам список с actionIndex/blocking/atomic.
   Они включены в общий checkpoint schema 12 с проверкой владельцев, путей
   и aliases; локальная память самих действий остаётся отдельным участком.
2. `ActionWithDelay.delay/isDelaying` изменяются при подготовке/исполнении задержки;
   задержки есть у ActionTimeout. Они не являются компонентными Timer; их память,
   range/wrapper/aliases и EntitySupport registrations покрывает
   [delay codec](stage-0-v07-action-delays.md).
3. `MotionTimer.activeTime/timeToLive` и `MotionSequence.index/finished/activeMotion`
   покрывает [motion codec](stage-0-v07-motion-checkpoint.md). Общий обход явно
   включает скрытый child MotionTimer; прежняя annotated-карта его не содержала.
4. `InstructionRandomized.current/timeout` покрывает
   [randomized codec](stage-0-v07-randomized-checkpoint.md): выбранный holder
   перепривязывается к целевой карте без RNG; веса/range/reset/aliases сверяются.
5. `ActionAttack.attackReady/aimingTimeRemaining` и связанные providers/ownerRole,
   `BodyMotionMaintainDistance` со strafingDelay/pauseStrafing/target refs, а также
   поиск пути/steering требуют отдельных семантических контрактов. Декомпиляция
   подтверждает изменение aimingTimeRemaining/strafingDelay на dt и случайную
   подготовку новых интервалов. Снимок схемы не доказывает ненулевые значения live.
6. У волков дополнительно загружены восемь классов стаи/beacon/фильтров; полный
   инвентарь двух wolf-профилей в этом эксперименте совпал. Это не доказывает
   равенство всех role parameters, модели или gameplay bindings.

Каждый непокрытый участок остаётся препятствием для полной квалификации.
Неизменяемая конфигурация должна получить точные pins, runtime-память — codec и
проверку продолжения, ссылки/подписки — корректную повторную привязку либо отказ.
Копировать неизвестные объекты рефлексией или активировать действия ради восстановления нельзя.

## Проверка и следующий участок

**27.10.2026, 0.7.4:** актуальный `ai_inventory` на новых Frozen Fox/обоих волках
не изменил выбранный AI или serialized ECS. Fox: 57 классов/556 объектов/633 пути;
каждый волк: 65/669/751. Расширенный обход видит скрытые MotionTimer children,
включая BodyMotionWander/BodyMotionNothing. Полный отчёт выводится в локальный
lab log. Разбор восстановленных значений, контекста и непокрытой памяти — в
[сверке сохранности](stage-0-v07-restoration-coverage.md); собственная метка
UNREVIEWED инвентаря не означает, что всем этим полям нужен отдельный codec.

Позиции скрытых Instruction/ActionSequence ActionList уже включены в
[checkpoint schema 12](stage-0-v07-randomized-checkpoint.md). Прочие instruction fields,
combat/movement refs,
подписки и полные pins/time/store остаются открытыми. Inventory содержит схемы
полей, не весь heap, не их живые значения и не RestorationPolicy.Ready.
