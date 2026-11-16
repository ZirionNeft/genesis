# 0A: память MotionTimer и MotionSequence

**Проверено 27.10.2026 на 0.7.4. 0A IN_PROGRESS, D13 OPEN.**
[NativeMotionState](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeMotionState.java)
включён в общий лабораторный [checkpoint schema **12**](stage-0-v07-binding-context.md). Игровой допуск закрыт.

## Контракт

- Body/HeadMotionTimer: `activeTime/timeToLive`, точные границы времени, класс,
  пути/aliases wrapper и вложенного motion. Общий bounded обход явно следует
  скрытому `MotionTimer.motion`; annotated API сам не показывает этот child.
- Body/HeadMotionSequence: `index/finished/activeMotion`, `looped/restartOnActivate`,
  упорядоченные шаги и их классы/все пути/aliases. Active pointer хранится как
  канонический индекс первого совпадающего шага и привязывается к целевому объекту.
  Native `restart()` может изменить index без очистки activeMotion; эти поля
  сохраняются независимо, без нормализации. Неизвестный active pointer запрещён.
- Restore не вызывает activate/deactivate/restart/computeSteering, не перебирает
  RNG и не меняет steps/child/конфигурацию. Начальное `(0,0)`, overshoot таймера,
  деактивированная и завершённая последовательности различаются.
- Все **десять preflight** завершаются до первой записи; изменённые параметры,
  шаги/aliases, неизвестные подклассы/чужие motions, циклы и некорректная память
  дают отказ. Чужой motion запрещён до вызова его методов обхода.
- Внешняя schema 1/2/3/4 отклоняется. Exact JAR pin, scope и предел 2 MiB прежние;
  расширенный обход меняет структурный graph hash. Внутренние bounds: 1024
  timer/sequence объектов, 4096 путей/шагов; это не новые defaults GDD.

## Проверка и границы

15 native JUnit-тестов: продолжение со второго шага на новых объектах без повтора
первого, истечение/overshoot, loop/restartOnActivate, head/body, null/finished,
native restart с независимым active pointer, скрытые children, aliases, immutable
round trip, malformed/bounds и поздний отказ без изменения Timer/delay.
Debugger подтвердил index 1/activeTime 0.25 у исходной последовательности и
index 0 у пересобранной до добавления восстановления.

Frozen Fox/Wolf_Black/Wolf_White: по 9 motion timers/5 sequences, синтетическая
память восстановлена вместе со всем selected snapshot после обычного возврата
и обоих прежних отказов add; тот же NPC/UUID, serialized baseline сохранён.
Fixture/marker удалены, lab JVM остановлены; основной сервер/мир не менялись.
Сырые протоколы остаются локально в `run/`.

InstructionRandomized включён в [общий снимок](stage-0-v07-randomized-checkpoint.md).
Далее — прочие instruction fields, controller/steering,
цели/подписки/внешние эффекты, полные binding pins и правила времени. Продолжение
на native Nothing motions в JUnit и синтетический seed на Frozen не принимают
естественное движение всего NPC. Durable store/crash recovery и Ready отсутствуют.
