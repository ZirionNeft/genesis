# 0A: отказ полного перехода NPC и ограниченное восстановление

**25.10.2026, Hytale 0.7.4.** Новая Frozen Fox прошла обычный переход
Fox → Genesis_CompatibilityFox → Fox, два отказа native RoleChangeSystem.addEntity
и восстановление того же NPC/UUID. Итоговый сериализованный снимок полностью
совпал с baseline. **Полный runtime rollback AI не принят; 0A IN_PROGRESS, D13 OPEN.**

Это прежние 372 проверки плюс три теста условий включения лаборатории.
Нормативный GDD/JSON и игровые допуски не менялись.

## Изоляция стенда

[NpcRoleFailureLab](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NpcRoleFailureLab.java)
отключён по умолчанию. Для регистрации одновременно нужны:

- `-Dgenesis.compatibilityNpcFailureLab=true`;
- canonical UUID в `-Dgenesis.compatibilityLabWorldId=...`;
- рабочий каталог с именем `genesis-npc-failure-lab`, проверенный через toRealPath;
- файл `.genesis-npc-failure-lab` в нём с тем же UUID, максимум 128 байт.

Действия дополнительно требуют мир genesis_failure_lab с точным UUID, world
thread, ConsoleSender и permission genesis.prototype.compatibility.failurelab.
Обычный runServer использует каталог run и не включает лабораторию даже при
передаче её Gradle-флагов. Sentinel/permission не считаются provenance/правом
приручения. Проверки настроек — [тесты](../src/test/java/dev/ifelse/zirion/genesis/prototype/compatibility/NpcRoleFailureLabTest.java).

Запускался отдельный JVM на 127.0.0.1:5521, JDWP 127.0.0.1:5006, offline,
без переноса credentials. Основа — копия существующего резервного dev-мира,
с новым UUID и именем. Основной сервер/мир не перезапускались и не служили целями
отказов. Установленный Genesis JAR совпал с build/libs по SHA-256; server artifact
тот же 0.7.4: `23fad4c8d42b73b4139540bbae26ca0b8a43388f1e07e7b423d616e81834fa79`.

Стенд создаёт только одну новую Fox за процесс, Frozen добавляется до SPAWN.
Позиция -848.5,121,283.5 — из прежнего проверенного сценария; секция -27,3,8
загружается без генерации. UUID цели нельзя передать командой. Prepare удерживает
исходные NPC/Role/Ref, компоненты по идентичности объектов и сериализованный
baseline в прежнем RoleProbeMarker. Объектный список **не является** восстановимой
копией runtime-значений. Формат/ID marker не менялись, ownership/геном/store нет.

Fault-системы проверяют мир/поток, созданный UUID, operation/marker scope, тот же
NPCEntity и Frozen. Каждое вооружение одноразовое. Holder fault идёт **после
RoleBuilderSystem**, до регистрации Ref; Ref fault — после NPCSystems.AddedSystem.

Команда: `genesisnpcfailurelab <action> --world genesis_failure_lab`.
Действия: spawn/prepare/enter/return/fail_holder/fail_ref/recover/status/finish.
Дополнительный `selection_check` после prepare проверяет на отдельных native SensorEntity
порядок выбора целей, collector implementation и EncounterMember.rememberFor:
одинаковая конфигурация принимается, изменённая отклоняется до записи отдельного Timer.
Sensor execution/сбор целей не запускаются; selected payload и сериализованный NPC
до/после должны совпасть. [Формат и текущая проверка](stage-0-v07-binding-context.md).
Ожидание загрузки асинхронное, tick не ждёт future. Действия выполняются
последовательно с проверкой результата; queued — запрос, результат проверяет status.

## Результат

**25.10.2026, отдельная JVM/копия backup-мира:** новая Frozen Fox прошла полный
RoleChangeSystem с отказами до/после регистрации Ref и ограниченным source
rebuild на том же NPC/UUID. После очистки legacy world attachment и восстановления
source serialized final=baseline; marker/fixture удалены. Lab завершён,
основной сервер не менялся. Role/Timers/StateSupport заменились — точный runtime
rollback этим сценарием не доказан.

## Почему повторное add не восстановило Holder

Первый recovery получил `Entity is already in a world!`. Отладчик показал:
NPC.reference=null, активного представления нет, но NPC.world ещё genesis_failure_lab.
Стек: Entity.loadIntoWorld → LegacyEntityHolderSystem.onEntityAdd → Store.addEntity
→ LabCommand.run. Один из предшествующих Holder callbacks уже присоединил legacy
Entity к миру. Это дополнительный эффект add, не видимый по валидности Ref.

Теперь recovery проверяет отсутствие активной цели/валидного legacy Ref и чужого
World, резервирует единственный caller Ref, очищает подтверждённую привязку через
unloadFromWorld и восстанавливает source metadata/Role=null на **том же** NPC.
Native add строит source AI заново. Ошибка удерживает evidence и запрещает повтор.

Это ограниченное восстановление известной Frozen fixture в текущей JVM.
Оно не отменяет эффекты произвольных callback, не восстанавливает старые таймеры/
подписки и не переживает crash. Прямые изменения Role metadata здесь не являются
принятым игровым takeover API. RESTORATION_UNVERIFIED сохраняется.

## Условия и ограничения

- Первоначальная зависимость Holder fault **перед** RoleBuilder изменила глобальную
  сортировку ECS: загрузка копии секции падала в PositionCacheSystems с отсутствующим
  PositionCache. Перенос после RoleBuilder восстановил обычную загрузку; ошибочный
  запуск не засчитан. Fault по-прежнему находится до регистрации Ref.
- Между медленными отдельными командами секция естественно деактивировалась даже
  при IsUnloadingChunks=false. Удержанный NPCEntity устарел; guards отказали без
  подмены объекта. Итоговый прогон непрерывен; recovery после reload не квалифицирован.
- На первоначальной позиции y=115 контроль **без переходов** показал Oxygen 100 → 73
  при прежних Role/Ref. Frozen не останавливает дыхание: это расхождение нельзя
  приписывать rollback. Позиция исправлена, строгое сравнение EntityStats сохранено.
- PTY/JLine задерживал команды; окончательный сценарий использовал штатный
  ConsoleSender через stdin pipe. Промежуточные копии/логи сохранены отдельно.
- Семь agent-breakpoints и временная attach configuration удалены, debugger
  отключён. Две пользовательские exception-breakpoints остались выключенными.
  Лабораторный сервер остановлен, основной процесс не обновлялся.



Далее по [контракту v2](stage-0-v07-restoration-contract.md) — проверенный обычный
reset активного NPC с сохранностью жизненных/чужих данных, доверенные
owner/controller/provenance/версии и права/Before*, контакт и durable coordinator 2A.
Точный старый путь/цель/временная память AI для приручения не требуются.
Lab-only source rebuild не считается проверенным игровым reset автоматически.
Стенд не принимает другие AI/rig bindings, активный бой, внешние моды, клиент,
crash recovery или taming; 0A/D13 остаются открыты.
