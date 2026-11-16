# 0A: задержки ActionTimeout и регистрации EntitySupport

**Проверено 27.10.2026 на 0.7.4. 0A IN_PROGRESS, D13 OPEN.**
[NativeActionDelays](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeActionDelays.java)
входит в лабораторный [NativeAiCheckpoint schema **12**](stage-0-v07-binding-context.md). Это выбранная память,
не полный rollback AI или допуск приручения.

## Контракт

- Независимо сохраняются `ActionWithDelay.delay/isDelaying`, пути/aliases каждого
  уникального native ActionTimeout, значения двух `delayRange`, `delayAfter`,
  concrete class и все пути вложенного action. Массив конфигурации не копируется
  ссылкой и не перезаписывается при restore.
- Сохраняется порядок `EntitySupport.delayingComponents` как ID внутри снимка.
  Restore привязывает их к **целевым** действиям, сохраняя объект native списка.
  Одного `isDelaying=true` недостаточно: без регистрации native tick не идёт.
- Неизвестный подкласс/чужой child, неизвестная/дублированная регистрация,
  активная задержка без регистрации, нечисловая/бесконечная память, изменённые
  range/wrapper/path/aliases дают отказ. Неактивная запись, ожидающая удаления
  следующим native tick, допустима; отрицательный остаток после overshoot сохраняется.
- Read не вызывает canExecute/execute/processDelay/registerWithSupport, не
  потребляет RNG и не запускает действия. Restore пишет только выбранную память
  и проверенный список регистраций; elapsed time не компенсируется.
- Все **десять preflight** общего снимка завершаются до первой записи.
  Schema 1/2/3/4 отклоняются; GEN1/генетические версии и формат marker не менялись.
  Прежние exact JAR pin, scope и общий предел 2 MiB обязательны. Внутренние bounds:
  1024 уникальных задержки/регистрации, 4096 путей; это не баланс/defaults GDD.

## Проверка

12 native JUnit-тестов: продолжение через `EntitySupport.tick`, prepared/active/
overshoot/pending removal, порядок/целевые ссылки, aliases/параметры, immutable
round trip, closed/bounded payload и поздний отказ без изменения Timer.
Debugger подтвердил остановку отсчёта без регистрации и продолжение после неё.

На новых Frozen Fox/Wolf_Black/Wolf_White по 24 задержки; seed задаёт 12 активных
регистраций без исполнения действий. После обычного возврата и обоих прежних
отказов add весь selected snapshot немедленно равен baseline; NPC/UUID прежние,
serialized ECS сохранён. Marker/fixture удалены, три lab JVM остановлены.
Основной сервер/мир не менялись. Логи/дампы остаются локально в `run/`.

MotionTimer/MotionSequence покрыты [отдельной частью](stage-0-v07-motion-checkpoint.md).
InstructionRandomized покрыт [отдельной частью](stage-0-v07-randomized-checkpoint.md).
Далее: прочие instruction fields,
цели/подписки/внешние эффекты и полные binding pins. Остальные поля EntitySupport
(sensorScope/deferredActions), время/не-Frozen acceptance, durable coordinator/
crash recovery не покрыты. RestorationPolicy.Ready и игровой допуск не выданы.
