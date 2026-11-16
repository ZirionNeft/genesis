# 0A: согласованный снимок выбранных полей AI

Выбранные StateSupport/base flags объединены с Timer/переходами.
Проверено 26.10.2026 на Frozen Fox/обоих волках. Актуальная общая оболочка —
[schema 12 с context/parameter guards](stage-0-v07-binding-context.md); полного rollback AI нет.

## Реализация

[NativeAiCheckpoint](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeAiCheckpoint.java)
объединяет восемь immutable частей памяти и context/parameter guards в одном callback мира. Здесь описаны первые
четыре; остальные — [ActionList](stage-0-v07-action-queues.md) и
[delays/EntitySupport](stage-0-v07-action-delays.md),
[motion](stage-0-v07-motion-checkpoint.md),
[randomized](stage-0-v07-randomized-checkpoint.md):

1. Прежние memory/layout Timer.
2. Прежние shape/cursors StateTransitionController.
3. [NativeStateCore](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeStateCore.java):
   state/substate, componentLocalStateMachines, needClearOnce, clearHeadMotion и
   clearBodyMotion. Для проверки цели сохраняются именованная карта всех main/
   substate индексов, start state/substate, local keys/default-return-value и
   null/presence/биты auto-reset. Отсутствующий local map отличается от пустого.
4. [NativeInstructionFlags](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeInstructionFlags.java):
   ActionBase.triggered/active и SensorBase.triggered. Класс, once, пути и общий
   object alias-pattern являются обязательной частью binding этих флагов.

Обход main/interaction/death/transition деревьев теперь общий для Timer и флагов;
сохраняются прежние bounds/цикл-проверки/структурный hash. Изменение once, класса,
пути или совместного использования объекта отклоняется. Конкретные ActionBase/
SensorBase реализации должны происходить из exact серверного JAR. Дополнительные
поля их подклассов этим codec не объявляются сохранёнными.

Capture не вызывает pollNeedClearOnce, clearOnce, matches/canExecute или проверки
завершения. Все необходимые закрытые accessor проверяются при opt-in setup на
прежнем exact SHA-256 Hytale 0.7.4. В мире нет IO артефакта.

Перед первой записью **все десять** preflight должны завершиться успешно.
Ephemeral write-планы выполняются сразу в том же callback без await/tick между
ними. State устанавливается с skipTransition=true без повторного запуска
переходов; pending clearOnce записывается точно, затем возвращаются остальные
части. Restore не вызывает activate/deactivate/setOnce overrides и не применяет
внешние эффекты действий. При позднем отказе binding до записи более ранние части
не меняются; это проверено на настоящем Timer и native once-конфликте.

Это preflight-гарантия выбранного участка, **не** crash-atomic ECS/store transaction.
Нет компенсации произвольного сбоя во время записи/остановки процесса.
JSON/BSON оболочка schema 12 ограничена 2 MiB, вложенные codec имеют собственные
лимиты/pins; timer/transition scope и hashes деревьев флагов/таймеров обязаны
совпадать. Карта StateSupport ограничена 128 состояниями × 128 substates,
локальная память — 256 ключами. Нормативные defaults GDD не менялись.

## Результат

**26.10.2026, 0.7.4:** новые Frozen Fox/оба волка: Combat.Default, pending clear
и triggered flags восстановлены вместе с Timer/переходами после обычного возврата
и обоих отказов add. Выбранный payload, NPC/UUID и serialized baseline совпали.
Live local values проверены только на 0; ненулевые значения и active — в native
JUnit. Это выбранные поля, не весь StateSupport или полная сохранность AI.

## Проверки и оставшаяся работа

11 новых тестов: native once/triggered/activation flags и sensor gate, общие
объекты, отказы once/class/path/alias до записи, pure capture/immutable payload,
state mapping/local/pending flags round trip, неверные state/substate/local keys/
reset map, absent/empty, общий late-preflight отказ без изменения native Timer,
scope/hash частей, закрытый bounded combined payload и невозможные sensor flags.
StateSupport требует полный NPCPlugin: его доступ/запись проверены живым стендом;
JUnit проверяет чистые data/codec/invariants, не создаёт поддельный NPCPlugin.
Ненулевые local values проверены в codec-тесте, live — только значения 0.
Ненулевой active проверен на native ActionTimer в JUnit, не на всех игровых действиях.

В StateSupport ещё не сохраняются interaction/player refs, очереди взаимодействий,
hint/context и другие поля; per-component символические local-state схемы не
закреплены, полные role/dependency pins/busy rules/параметры ещё TODO.
Сохранённые base flags не заменяют дополнительные состояния конкретных инструкций,
motion controller/steering, цели, подписки/сообщения
и внешние эффекты. Возврат active=true сам по себе не восстанавливает подписку.

[Inventory](stage-0-v07-instruction-inventory.md) содержит схему annotated-графа.
Позиции скрытых очередей, задержки/регистрации и выбранная motion memory
и InstructionRandomized включены в общий снимок. Далее — прочая память
инструкций, controller/цели/подписки;
для каждого нужен codec либо явный отказ допуска.
Затем время/не-Frozen acceptance и durable coordinator/reconciliation.
Нет квалификации RestorationPolicy.Ready, игрового принятия или restore после
reload/crash. Генетика и нормативные GDD/JSON не менялись.
