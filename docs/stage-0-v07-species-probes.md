# 0A: матрица видов и серверный прогон двух вариантов волка

**16.11.2026, текущая цель Hytale 0.7.7. 0A IN_PROGRESS, D13 OPEN.**
Серверные технические циклы Wolf_Black и Wolf_White — **PASS**.

## Матрица 12 исходных видов

Основа — [инвентарь точного артефакта 0.7.7](stage-0-v07-vanilla-inventory-0.7.7.json)
и живые свидетельства ниже/Fox (архив: `docs/.local/stage-0-v07-batch-probe.md`).
Статический инвентарь содержит пути, хеши, прямые модели/клипы и их ограничения;
его исторические поля UNVERIFIED не переписываются по результатам другого теста.
Обозначение модели в таблице — ID, а не доказательство совместимости rig/клипов.

| Вид GDD | Кандидаты Role ID | Model ID в инвентаре | Серверный технический цикл | Допуск к приручению |
| --- | --- | --- | --- | --- |
| genesis:wolf | Wolf_Black, Wolf_White | Wolf_Black, Wolf_White | [Frozen restart/unload/load PASS на 0.7.7](stage-0-v08-lifecycle-077.md); active контакт/reset PASS 16.11 на 0.7.7, [границы](stage-0-v08-active-contact-reset.md) | UNVERIFIED |
| genesis:fox | Fox | Fox | [Frozen restart/unload/load PASS на 0.7.7](stage-0-v08-lifecycle-077.md); active контакт/reset PASS 16.11 на 0.7.7, [границы](stage-0-v08-active-contact-reset.md) | UNVERIFIED |
| genesis:hyena | Hyena | Hyena | TODO | UNVERIFIED |
| genesis:horse | Horse | Horse | TODO | UNVERIFIED |
| genesis:deer | Deer_Doe, Deer_Stag | Deer_Doe, Model_Deer_Stag | TODO | UNVERIFIED |
| genesis:antelope | Antelope | Antelope | TODO | UNVERIFIED |
| genesis:bison | Bison | Bison | TODO | UNVERIFIED |
| genesis:boar | Boar | Boar | TODO | UNVERIFIED |
| genesis:mosshorn | Mosshorn, Mosshorn_Plain | Mosshorn, Mosshorn_Plain | TODO | UNVERIFIED |
| genesis:raven | Raven | Raven | TODO | UNVERIFIED |
| genesis:owl | Owl_Brown, Owl_Snow | Owl_Brown, Owl_Snow | TODO | UNVERIFIED |
| genesis:hawk | Hawk | Hawk | TODO | UNVERIFIED |

Для **каждой** строки возрастные сигналы ванильного NPC ещё не подтверждены,
начальный возраст Genesis — UNDECIDED; owner/primaryController/provenance и
безопасное принятие — UNVERIFIED. Поэтому ни один вид этой матрицей не включён
в игровой taming. Наличие Role ID не доказывает свободного controller.
Отсутствие клиентского rig/clip-прогона и авторизации — причины недопуска
даже для Wolf/Fox. Для остальных десяти видов дополнительно нет живого
серверного прогона. Взрослый возраст нельзя предполагать по выбранной модели.

Серверные Frozen сценарии ниже сохранены как свидетельства 0.7.4;
[повтор restart/unload/load на 0.7.7](stage-0-v08-lifecycle-077.md) принят отдельно,
как и active контакт/reset и отказы authority/admission.
[Переход и границы](hytale-0.7.7.md).

## Изменения стенда

[RoleProbeProfile](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/RoleProbeProfile.java)
задаёт закрытые пары source/alias/model и имена команд. Alias каждого волка —
Variant своего исходного Role ID с пустым Modify. Переход остаётся с
changeAppearance=false; смена rig, модели или поведения этим не проверяется.

| Профиль | Команда | Дополнительное Gradle property для UUID |
| --- | --- | --- |
| fox | genesisroleprobe | genesisCompatibilityEntityId (прежнее имя) |
| wolf_black | genesiswolfblackprobe | genesisCompatibilityWolfBlackEntityId |
| wolf_white | genesiswolfwhiteprobe | genesisCompatibilityWolfWhiteEntityId |

Общие флаги — `genesisCompatibilityRoleProbe=true`, точный
`genesisCompatibilityWorldId`; read-only probe включается отдельно как раньше.
UUID опциональны по профилям; без UUID профиль не получает изменяющую команду.
Все заданные UUID проверяются до регистрации: canonical UUID, разные между
профилями. Ошибка одного не оставляет частично включённый набор команд.

Формат/ID [RoleProbeMarker](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/RoleProbeMarker.java)
**не менялся**. Профиль определяется по исходному RoleName в сохранённом baseline.
Проверка допускает только соответствующую пару source/alias и сверяет профиль
marker с командой. Snapshot лисицы нельзя использовать для перехода волка;
другие поля NPC и чужие компоненты по-прежнему сравниваются целиком.

Добавлены четыре JUnit: сохранность codec/snapshot для всех профилей и отказ
чужим ролям; неизвестные/alias baseline; атомарная проверка конфигурации и
запрет повторного UUID; точные Reference/Type/пустой Modify упакованных alias.

## Подготовка новых fixture без клиента

Отдельный флаг `-PgenesisCompatibilityCreateFixtures=true` регистрирует только
консольную `genesisrolefixture <wolf_black|wolf_white> <x> <y> <z> --world <name>`.
По умолчанию флаг false. Право — `genesis.prototype.compatibility.fixture.create`.
Мир должен совпасть с явно заданным world UUID; координаты конечные, секция
существует, генерация запрещена. Загрузка асинхронная с timeout 15 секунд,
продолжение — в потоке мира, без join/future wait на tick.

Вызов нативного NPCPlugin.spawnEntity создаёт **новый** ванильный тестовый NPC
со свежим UUID и случайным нативным масштабом ModelAsset. Frozen добавляется
в Holder **до** SPAWN. Чужие/существующие животные не принимаются и не копируются;
геном/кандидат/питомец/прогресс исследования не создаются. Это администраторская
подготовка стенда, не игровое рождение или crash-safe транзакция Genesis.

Применяется один attempt на профиль за процесс, резервируется до async-загрузки;
настроенный профиль/Fox/повторный вызов отклоняются, включая повтор после ошибки.
Автоспавна/автоповтора нет. После подготовки записать выданные UUID, сохранить
мир и перезапустить **без флага создания**, с UUID в свойствах профилей.
Повторная ручная подготовка в новом процессе не является механизмом восстановления.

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
Клиентская rig/clip-проверка и решение начального возраста остаются открыты.
Остальные десять видов проверяются до их игрового включения. Store/CAS/outbox
и crash recovery требуют этапа 2A; одинаковые данные после normal restart
не доказывают эти гарантии. 0A/D13 не закрыты.
