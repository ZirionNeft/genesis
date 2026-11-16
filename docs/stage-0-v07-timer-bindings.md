# 0A: связи таймеров с инструкциями AI

**26.10.2026. Структурная карта потребителей Timer и проверка перед записью
реализованы. Native-сценарий на новых Frozen Fox/обоих волках PASS;
полный откат AI не принят, 0A IN_PROGRESS, D13 OPEN.**


## Результат

[Память Timer](stage-0-v07-timer-checkpoint.md) раньше сравнивала только количество
и тип ячеек. Одинаковое число таймеров не исключает перепутанную привязку к AI.

[NativeTimerLayout](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeTimerLayout.java)
читает фактические ссылки `SensorTimer.timer` и `ActionTimer.timer`, связывает их
по object identity с ячейками Timers и сохраняет для каждой ячейки отсортированные
пути потребителей. Все ячейки должны иметь хотя бы одного известного потребителя;
таймер инструкции, отсутствующий в компоненте, вызывает отказ. Это read-only обход,
без повторной сборки роли, исполнения действий или выделения новых native слотов.

Три корня — main, interaction, death. `Role.componentCount()/getComponent()`
показывает только main; два других корня читаются явно. Обход сохраняет SHA-256
строк путей/классов/количества детей/отсутствующих узлов. Общий leaf учитывается
на каждом пути; цикл среди предков отклоняется. Ограничения лаборатории: до
4096 посещённых узлов и глубина до 128. Закрытый доступ к двум полям разрешён
только с token точного серверного JAR из предыдущего шага; оба accessor проверяются
при opt-in setup, до работы с NPC.

[BoundTimerCheckpoint](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/BoundTimerCheckpoint.java)
объединяет карту и прежний независимый payload памяти. Собственная закрытая схема
1 содержит Layout и Memory; лимит 256 KiB, число слотов двух частей обязано совпасть.
Это отдельная лабораторная оболочка, формат raw memory/GEN1/marker не менялся.
В prepare все readers/round trip завершаются до публикации operation и установки
marker. Перед timer_restore карта читается заново в том же callback мира.
Любое отличие структуры/путей/связей даёт отказ **до первой записи**; далее прежний
codec проверяет scope, типы и полный layout памяти. Автоматического remap по индексу
или имени нет. Только успешная проверка разрешает запись в прежние целевые объекты.

## Наблюдённые native-имена

Имена остаются в BuilderSupport и не переносятся в Timers. Logpoint в
`BuilderSupport.allocateTimers()` прочитал `timerSlotMapper.getSlotMappings()`
на сборке source/alias/возврата, включая отказы add. Native-имена ниже —
наблюдение exact сборок, **не зашитая в код таблица индексов для допуска**.
Исполняемая проверка использует фактические связи объектов с путями инструкций.

| Слот | Fox | Wolf_Black / Wolf_White |
| --- | --- | --- |
| 0 | NapTimer | NapTimer |
| 1 | TargetSwitchTimer | TargetSwitchTimer |
| 2 | AggroTimer | TurnTimer |
| 3 | Combat_Back_Off | AggroTimer |
| 4 | отсутствует | Combat_Back_Off |

В этих сборках `valueStoreBuilder=null`; это не означает, что ValueStore никогда
не используется другими NPC или расширениями. Отдельный codec ValueStore пока
не реализован. Выбранные StateSupport/base flags входят в общий checkpoint; остальные поля,
движение, цели, сообщения и подписки ещё требуют отдельных codec.

## Результат

**26.10.2026, 0.7.4:** новые Frozen Fox/оба волка сохранили карту slot bindings
после обычного возврата и обоих отказов add; Timer memory восстановлена,
NPC/UUID/serialized baseline сохранены. Имена native mapper наблюдены debugger;
индексы не зашиты как таблица допуска. Лабораторные fixture очищены.

## Оставшиеся границы

Структурный hash **не является полным binding fingerprint**. Он не включает
значения параметров всех узлов и содержимое/версии всех определений роли.
Совпадение hash у двух волков не доказывает совпадение model/rig/статов или прав.
Имена получены debugger-наблюдением; не реализован production collector имён.

Transition actions и скрытые ActionList включены в карту
[общего checkpoint schema 12](stage-0-v07-action-queues.md). Наличие известных
потребителей не доказывает полноту карты всех подсистем. Нужны полные pins
определений роли/зависимостей, прочая память AI, время/не-Frozen acceptance
и durable restore. Ready и игровой допуск не выданы.
