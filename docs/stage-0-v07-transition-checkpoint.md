# 0A: очереди действий переходов состояния

**26.10.2026. Таблица переходов включена в карту Timer; независимый codec и
восстановление позиций очередей реализованы. Проверены новые Frozen Fox и оба
волка. Это не полный restore действий/AI; 0A IN_PROGRESS, D13 OPEN.**


## Реализованный участок

[NativeTransitionGraph](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeTransitionGraph.java)
читает StateTransitionController: сортированные ключи рёбер, одиночные/составные
holders, приоритеты веток, общие ActionList, blocking/atomic и типы действий.
Общим спискам назначаются канонические ID по первому появлению при обходе
сортированных рёбер; alias-pattern проверяется при восстановлении. Замена одного
общего списка несколькими независимыми с одинаковыми типами не проходит.

Состояние очереди: runningActions сохраняется как ключ ребра, currentIndex
составных holders и actionIndex каждого уникального ActionList — как числа.
Capture не вызывает canExecute/hasCompletedRun: эти native методы способны
сбросить индекс даже при внешне read-only проверке завершения.
Позиция `index == count` сохраняется как native completion-pending, не нормализуется.
Чужой running pointer, отрицательные/выходящие за границы индексы и неизвестные
native реализации дают отказ без исправления исходного состояния.

[NativeTransitionCheckpoint](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeTransitionCheckpoint.java)
хранит immutable shape/cursors и лабораторный scope world/entity/operation/source
profile. Закрытый JSON/BSON payload schema 1 содержит точный server SHA-256.
Сначала проверяются scope, вся целевая shape/alias-pattern и курсоры; затем числа
и running pointer записываются в **новые целевые** native объекты. Старые Holder/
Role/ActionList не становятся recovery-ссылками. Восстановление не исполняет
действия, не вызывает activate/deactivate и не применяет повторно внешние эффекты.

Закрытый доступ привязан к exact JAR 0.7.4 из протокола Timer и проверяется при
opt-in setup до работы с NPC. Пределы стенда: 128 рёбер, 16 веток на ребро,
256 уникальных списков, 1024 непосредственно содержащихся действия, payload
256 KiB. Пределы проверяются до полного обхода крупных списков; это не defaults GDD.

NativeTimerLayout теперь явно принимает контроллер переходов и добавляет его
списки к main/interaction/death. Пути содержат ключ ребра/ветку/приоритет/list ID;
общий обход остаётся bounded. Наличие пустого контроллера и его отсутствие
различаются. Timer, используемый только в переходе, больше не теряется при
сборе потребителей. На трёх проверенных профилях дополнительных Timer consumers
в переходах **не обнаружено**; отдельный native-тест проверяет такой случай.

## Результат

**26.10.2026, 0.7.4:** новые Frozen Fox/оба волка: 24 ребра/5 shared lists,
синтетические позиции восстановлены после обычного возврата и обоих отказов add;
тот же NPC/UUID и serialized baseline. Native JUnit проверяет продолжение
частичных ActionList/composite веток, terminal pending, aliases и отказы до записи.
Искусственный seed не доказывает естественную работу всего AI.

## Проверки и границы

13 новых тестов на **настоящем** native StateTransitionController, созданном через
его builder API в памяти: приоритеты/общие списки, pure capture, round trip,
возобновление частичного ActionList и составной ветки на новых объектах,
completion-pending без сброса, scope/shape/alias отказы до записи, Timer только
в переходе, absent/empty, неверные позиции/закрытая схема/pins/лимиты,
immutable payload, чужой running pointer и испорченный native cursor без
нормализации. Частичное выполнение в тестах использует native ActionTimerContinue
без world/IO, поэтому оно не доказывает поведение остальных действий.

Этот codec сохраняет позиции очередей, а не память всех действий.
StateSupport/base flags и скрытые ActionList обслуживаются отдельными частями
[общего checkpoint schema 12](stage-0-v07-action-queues.md).
Задержки/прочие instruction fields, motion/цели/подписки/внешние эффекты,
полные role/dependency pins, время/не-Frozen acceptance и durable restore
ещё требуют реализации. Ready и игровой допуск не выданы.
