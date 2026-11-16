# 0A: позиции скрытых очередей Instruction/ActionSequence

Скрытые ActionList включены в общий selected checkpoint schema 12.
Проверено 26.10.2026 на Frozen Fox/обоих волках; 0A IN_PROGRESS, D13 OPEN.

## Реализация и инварианты

[NativeActionQueues](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeActionQueues.java)
читает конкретные закрытые поля `Instruction.actions`, `ActionSequence.actions` и
ранее найденные списки StateTransitionController. Это списки, которые native
annotated API скрывает, отдавая вместо них отдельные дочерние действия.
Произвольного обхода heap или копирования неизвестных объектов нет.

Для каждого **уникального ActionList** сохраняются:

- Все пути владельцев и их concrete classes. Общий список между несколькими
  инструкциями, ActionSequence или transition branches имеет одну позицию.
- Blocking/atomic и последовательность классов прямых действий как structural guard.
- ActionIndex, включая допустимую позицию `count` — завершён, но native completion
  ещё не был потреблён. У пустого списка допустим только 0.

Идентификатор списка — порядок первого появления при прежнем детерминированном
обходе, а не identityHashCode или старый Java reference. Снимок содержит независимые
immutable данные. Ephemeral View хранит ссылки **целевых** списков только для
немедленной записи в том же callback мира. Владелец и список должны происходить
из exact серверного JAR; неизвестный ActionList subclass/внешний owner запрещён.
Для Instruction допускаются native subclasses из того же JAR, включая Randomized;
сохраняется только унаследованный список, не current/timeout самого Randomized.

Before-write preflight сравнивает graph hash, список владельцев, object alias-pattern,
blocking/atomic, direct action types и валидность текущих позиций цели. Замена
двух общих списков раздельными, объединение разных списков или перенос владельца
отклоняются. Записывается только actionIndex; объекты/массивы действий не заменяются,
blocking/atomic не переписываются, canExecute/hasCompletedRun/activate/deactivate
не вызываются. Пустые списки вообще не записываются: native EMPTY_ACTION_LIST
является singleton и может использоваться другими NPC.

Native Instruction требует инициализированный NPCPlugin. Его accessor проверяется
при opt-in setup после прежних проверок StateSupport, вне callback мира; в JUnit
не создаётся фиктивный NPCPlugin. Access/writes Instruction подтверждены live;
изолированные native-тесты используют ActionSequence/ActionList и переходы.
Прежний exact SHA-256 JAR 0.7.4 остаётся обязательным.

Лимиты: общий bounded обход 4096 посещений/128 глубины, не более 1024 уникальных
очередей, 4096 owner paths и 4096 direct actions по уникальным спискам. Это не лимиты
GDD или пользовательского контента, а ограничения отдельной лабораторной реализации.

## Общий снимок schema 12

[NativeAiCheckpoint](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeAiCheckpoint.java)
содержит `Queues` и [delays/EntitySupport](stage-0-v07-action-delays.md). Перед
записью выполняются **все десять preflight**; поздний конфликт очереди не меняет ранее проверенный Timer.
Очереди используют graph hash остальных частей; world/entity/operation/profile и
server pin задаются внешним общим снимком через прежние timer/transition headers.
Отдельного durable/scoped queue provider здесь нет.

Внешняя лабораторная схема — **12**; прежние JSON schema 1–11 отклоняются. Это версия экспериментального
selected-AI payload; GEN1/генетическая схема/GDD/нормативные JSON не менялись.
Закрытые поля вложенных BSON и общий предел 2 MiB сохранены.

Позиции верхних transition lists присутствуют и в прежней части Transitions, и
в глобальной карте Queues. Constructor общего снимка проверяет **каждую ветку**:
приоритет/edge/path/list ID, blocking/atomic/action types и одинаковый cursor.
Соответствие transition list ID и global queue ID должно быть взаимно однозначным;
неполное покрытие, лишний owner или противоречивые позиции/aliases отклоняются.
Поэтому оба write-плана записывают одинаковое значение в тот же целевой объект.
Валидация не объявляет structural hash полным fingerprint роли/параметров.

## Проверки и результат

**26.10.2026, 0.7.4:** новые Frozen Fox/оба волка: 88/104/104 ActionList,
синтетические cursors восстановлены вместе со всем selected payload после обычного
возврата и обоих прежних отказов add. Тот же NPC/UUID, serialized final=baseline;
marker/fixture удалены. Лаборатория остановлена, основной мир не менялся.

Native JUnit доказывает blocking continuation: после restore cursor=1 выполняется
второе действие без повторного первого. Также проверены terminal pending,
empty singleton, shared/split/merged aliases, late preflight без записи Timer,
transition/queue consistency и malformed/bounded payload.
Live synthetic seed на Frozen fixture не доказывает продолжение боя/движения/
подписок; для Fox cursor=1 завершает единственный action, а не прерывает его.
Полного rollback, Ready и игрового допуска нет.

## Далее

Позиции известных ActionList закрыты в пределах лабораторного selected snapshot.
ActionWithDelay/EntitySupport покрыты [отдельной частью](stage-0-v07-action-delays.md).
MotionTimer/MotionSequence покрыты [motion codec](stage-0-v07-motion-checkpoint.md).
InstructionRandomized покрыт [отдельной частью](stage-0-v07-randomized-checkpoint.md).
Цели/движение/подписки и внешние
эффекты остаются непокрытыми. Полные pins definitions/параметров/dependencies,
время/не-Frozen acceptance, durable coordinator/crash/reload ещё TODO.
Полная RestorationPolicy.Ready и игровой допуск не выданы.
