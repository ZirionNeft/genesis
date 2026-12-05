# 0A: границы отказа native ECS и восстановления NPC

**25.10.2026, Hytale 0.7.4. Шесть проверок изолированного native ECS PASS;
0A IN_PROGRESS, D13 OPEN.** Полный прогон `verifyDevelopment` —

## Что проверялось

[HytaleStoreFailureTest](../src/test/java/dev/ifelse/zirion/genesis/prototype/HytaleStoreFailureTest.java)
использует настоящие ComponentRegistry/Store/Holder/Ref/HolderSystem/RefSystem
из серверного JAR, а не mock этих классов. SHA-256 JAR 0.7.4:
`23fad4c8d42b73b4139540bbae26ca0b8a43388f1e07e7b423d616e81834fa79`.

Каждый тест создаёт отдельный registry/store в памяти и закрывает registry.
Два собственных компонента представляют сериализуемую идентичность fixture
и несериализуемый счётчик. Отказы намеренно создаются тестовыми callback;
resource IO запрещён. World, NPCPlugin, AI Role, реальный UUID lookup, native
disk provider и сохранённые Fox/Wolf в этом сценарии не используются.
Это квалификация ECS-пути, не тест полного RoleChangeSystem или игрового принятия.

## Наблюдения

| Сценарий | Результат |
| --- | --- |
| removeEntity(UNLOAD) → addEntity(LOAD) без отказа | Старый Ref невалиден, новый валиден; один активный объект; экземпляр runtime-компонента и его counter=37 сохранены |
| Исключение HolderSystem.onEntityAdd до регистрации | Исключение, активных объектов 0, старый Ref невалиден; изменение counter=91 в переданном Holder не отменено |
| Исключение RefSystem.onEntityAdded после регистрации | Исключение, но активных объектов 1; новый Ref валиден, старый невалиден |
| addEntity с заранее созданным caller Ref и тем же исключением | Caller Ref совпадает с Ref в callback и остаётся валидным; результат можно исследовать без повторного add |
| RefSystem ставит удаление через CommandBuffer | addEntity возвращает null; активных объектов 0, выданный callback Ref невалиден |
| copySerializableEntity при изменении runtime-счётчика | before.equals(after)=true при counter 37 → 91; runtime-компонент отсутствует в обоих снимках, copyEntity его копирует |

Тест после Holder-отказа отдельно отключает отказ и добавляет удержанный Holder:
counter остаётся 91, идентичность fixture прежняя. Это контролируемое продолжение
теста; native API не восстановил исходное значение автоматически. Такой способ
не объявлен общим recovery для настоящего NPC.

### Runtime-подтверждение

**25.10.2026:** изолированные native memory stores/JUnit и debugger подтвердили
0 активных объектов после holder-failure, 1 активный объект/валидный новый Ref
после ref-failure, null после callback-removal. Сериализованное равенство
не сохранило синтетический runtimeCounter; runtime-поля проверяются отдельно.

## Связь со сменой роли

Декомпиляция точного JAR в IDEA и прежний
[байткод-аудит](stage-0-v07-api-audit.md) показывают: RoleChangeSystem.tick
сначала удаляет NPC с UNLOAD, очищает Role и messaging/timers/evaluator/value
store/repulsion, затем вызывает addEntity(LOAD). Ветка catch логирует ошибку;
она не восстанавливает исходный AI и не возвращает вызывающей команде исход add.
Ветка null/невалидного Ref тоже логирует ошибку. Эти ветки полного NPC-пути
в данном прогоне не воспроизводились.

Нативный Store.addEntity вызывает HolderSystem до регистрации Ref, RefSystem —
после неё. Проверенные отказы в этих двух точках дают разные состояния ECS.
Поэтому ни исключение, ни успешная постановка requestRoleChange в очередь
не являются достаточным результатом транзакции Genesis.

Равенство RoleProbeSnapshot по-прежнему подтверждает только сериализованные
данные. RoleProbeMarker — сохранённое диагностическое свидетельство, не полный
runtime snapshot, ownership или восстановитель. Его формат/ID не менялись.

## Семантика clone/сериализации native API

Native `Timers.clone()` создаёт компонент с тем же массивом изменяемых
таймеров (shallow copy), а сериализация Holder значения таймеров не сохраняет.
`ValueStore.clone()` создаёт пустые ячейки, `StateSupport.clone()` возвращает
тот же объект. Поэтому ни clone, ни сериализация по умолчанию не являются
независимым checkpoint памяти AI; лабораторный NativeTimerCheckpoint сохраняет
значения семи полей отдельно (экспериментальный VarHandle-адаптер закрытых
полей, SHA-256 пин точного JAR). Протокол, пределы и результаты —
архив `docs/.local/stage-0-v07-timer-checkpoint.md`.

## Следствия для 0A/2A — проектный контракт, ещё не реализация

- До расхода/commit нужны доверенные права/control/provenance, проверенный binding
  и явный контракт того runtime-состояния, которое должно пережить переход.
- После ошибки add нельзя автоматически повторять добавление или создавать
  замену: сначала сверяются удержанный attempt Ref, фактическая идентичность,
  lookup и состояние операции. Валидный Ref сам по себе не доказывает завершённую
  инициализацию всех систем. Caller Ref полезен в текущей JVM, но не после crash.
- Нет активного Ref — также не доказательство завершённого отката: снятый Holder
  мог измениться, callback мог иметь внешние эффекты. Известный пустой store
  этого теста не заменяет журнал операции и reconciliation настоящего NPC.
- Будущий coordinator сохраняет creatureId/operationId/revision/activationEpoch,
  разделяет durable intent и подтверждённую активацию, удерживает восстановимые
  данные до разрешения исхода. Неоднозначный исход требует recovery/reconciliation;
  native ECS и Genesis store не объявляются одной транзакцией.

Полный rollback runtime AI, отказ add на настоящем изолированном NPC и проверка
восстановления, настоящий источник owner/controller/provenance, авторизация
и controlled adoption/release остаются TODO. Допуск RESTORATION_UNVERIFIED
не снят; bare native storage по-прежнему NOT_QUALIFIED для auto.

Позднее 25.10 прогон полного NPC-пути (архив
`docs/.local/stage-0-v07-npc-failure-lab.md`) подтвердил
два отказа и ограниченную реконструкцию source на той же Frozen Fox. Найдена
дополнительная legacy world attachment после отказа Holder; полный runtime rollback
не принят. Этот последующий результат не расширяет границы описанных выше ECS-тестов.
