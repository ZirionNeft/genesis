# 0A: матрица видов и серверный прогон двух вариантов волка

**16.11.2026, проверка Hytale 0.7.7. 0A IN_PROGRESS, D13 OPEN.**
Текущая платформа и границы приёмки — [Hytale 0.8.0](hytale-0.8.0.md).
Серверные технические циклы Wolf_Black/Wolf_White — **PASS**.

## Матрица 12 исходных видов

Основа — [инвентарь точного артефакта 0.7.7](stage-0-v07-vanilla-inventory-0.7.7.json)
и живые свидетельства ниже/Fox (архив: `docs/.local/stage-0-v07-batch-probe.md`);
кандидаты Role ID и TameRoleChange — в [матрице аудита](stage-0-v07-api-audit.md).
Модель — ID, не доказательство совместимости rig/клипов; исторические поля
UNVERIFIED инвентаря не переписываются по результатам другого теста.

| Вид GDD | Model ID в инвентаре | Серверный технический цикл |
| --- | --- | --- |
| genesis:wolf | Wolf_Black, Wolf_White | PASS — см. Wolf/Fox ниже |
| genesis:fox | Fox | PASS — см. Wolf/Fox ниже |

Остальные десять видов — TODO: hyena (Hyena), horse (Horse), deer (Deer_Doe,
Model_Deer_Stag), antelope (Antelope), bison (Bison), boar (Boar), mosshorn
(Mosshorn, Mosshorn_Plain), raven (Raven), owl (Owl_Brown, Owl_Snow), hawk (Hawk).

Wolf/Fox: [Frozen restart/unload/load PASS на 0.7.7](stage-0-v08-lifecycle-077.md);
active контакт/reset PASS 16.11 на 0.7.7, [границы](stage-0-v08-active-contact-reset.md).
У остальных десяти нет живого прогона.

Допуск каждой строки — UNVERIFIED (возрастные сигналы, начальный возраст
UNDECIDED, owner/primaryController/provenance — по [аудиту](stage-0-v07-api-audit.md));
ни один вид не включён в игровой taming. Наличие Role ID не доказывает
свободного controller; взрослый возраст нельзя предполагать по модели.
Отсутствие клиентского rig/clip-прогона и авторизации закрывает допуск даже
для Wolf/Fox.

Серверные Frozen сценарии ниже — свидетельства 0.7.4; [повтор
restart/unload/load на 0.7.7](stage-0-v08-lifecycle-077.md), active контакт/reset
и отказы authority/admission приняты отдельно; [переход и границы](hytale-0.7.7.md).

## Изменения стенда

[RoleProbeProfile](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/RoleProbeProfile.java)
задаёт закрытые пары source/alias/model и имена команд. Alias каждого волка —
Variant исходного Role ID с пустым Modify; переход остаётся с
changeAppearance=false, смена rig/модели/поведения не проверяется.

| Профиль | Команда | Дополнительное Gradle property для UUID |
| --- | --- | --- |
| fox | genesisroleprobe | genesisCompatibilityEntityId (прежнее имя) |
| wolf_black | genesiswolfblackprobe | genesisCompatibilityWolfBlackEntityId |
| wolf_white | genesiswolfwhiteprobe | genesisCompatibilityWolfWhiteEntityId |

Общие флаги — `genesisCompatibilityRoleProbe=true`, точный
`genesisCompatibilityWorldId`; read-only probe — отдельно как раньше.
UUID опциональны по профилям, без UUID профиль не получает изменяющую команду;
все заданные UUID проверяются до регистрации (canonical, разные между
профилями), ошибка одного не оставляет частично включённый набор команд.

Формат/ID [RoleProbeMarker](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/RoleProbeMarker.java)
**не менялся**. Профиль определяется по исходному RoleName baseline; проверка
допускает только соответствующую пару source/alias и сверяет профиль marker
с командой. Snapshot лисицы нельзя использовать для перехода волка; другие
поля NPC и чужие компоненты сравниваются целиком. Добавлены четыре JUnit:
codec/snapshot всех профилей и отказ чужим ролям; неизвестные/alias baseline;
атомарная конфигурация и запрет повторного UUID; точные Reference/Type/пустой
Modify упакованных alias.

## Подготовка новых fixture без клиента

Отдельный флаг `-PgenesisCompatibilityCreateFixtures=true` (по умолчанию false)
регистрирует только консольную `genesisrolefixture <wolf_black|wolf_white> <x> <y> <z> --world <name>`;
право — `genesis.prototype.compatibility.fixture.create`. Мир должен совпасть с
заданным world UUID; координаты конечные, секция существует, генерация
запрещена. Загрузка асинхронная (timeout 15 секунд), продолжение — в потоке
мира, без join/future wait на tick.

Вызов нативного NPCPlugin.spawnEntity создаёт **новый** ванильный тестовый NPC
со свежим UUID и случайным нативным масштабом ModelAsset; Frozen добавляется
в Holder **до** SPAWN. Чужие/существующие животные не принимаются и не
копируются; геном/кандидат/питомец/прогресс исследования не создаются. Это
администраторская подготовка стенда, не игровое рождение и не crash-safe
транзакция Genesis.

Один attempt на профиль за процесс (резерв до async-загрузки); настроенный
профиль/Fox/повторный вызов, включая повтор после ошибки, отклоняются;
автоспавна/автоповтора нет. После подготовки записать выданные
UUID, сохранить мир и перезапустить **без флага создания**, с UUID в свойствах
профилей; повторная ручная подготовка — не механизм восстановления.
Wolf_White использует ModelAsset с Parent Wolf_Black; runtime разрешил его
собственный ID. Клиентские текстуры/анимации/геометрия не принимались.
Сравнение native stats проверяет их сохранность, а не применение статов GDD.

## Результат серверного прогона

**25.10.2026, 0.7.4: PASS для новых независимых Frozen Wolf_Black/Wolf_White.**
Source → alias → save/restart/естественный UNLOAD-LOAD → source → cleanup:
тот же NPC/UUID, точные marker/operation/snapshot сохранены, final=baseline.
Fox неизменна. Создание fixture отдельно opt-in и выключено после подготовки.
Это не клиентская приёмка, ownership, другой rig/AI или игровой допуск.

## Следующая работа

Для первого набора Wolf/Fox требуются контролируемое принятие/освобождение,
контракт primaryController/provenance/прав и отказ чужому владельцу, другой
AI/rig binding и полный snapshot/rollback при отказе add. Runtime AI/timers/
messaging не восстанавливаются простым сравнением сериализованного Holder.
Клиентская rig/clip-проверка и решение начального возраста открыты; остальные
десять видов — до их игрового включения. Store/CAS/outbox и crash recovery —
этап 2A; одинаковые данные после normal restart не доказывают этих гарантий.
0A/D13 не закрыты.
