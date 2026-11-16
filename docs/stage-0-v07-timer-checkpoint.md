# 0A: независимый снимок native Timer

**26.10.2026. Первый конкретный codec памяти AI реализован и проверен на
Frozen Fox, Wolf_Black и Wolf_White в отдельной лаборатории 0.7.4.
Полный runtime rollback и игровой допуск не приняты; 0A IN_PROGRESS, D13 OPEN.**


## Что исправляет этот шаг

Native `Timers.clone()` создаёт новый компонент с тем же массивом изменяемых
таймеров. Это не независимый checkpoint. Сериализация Holder эти таймеры вообще
не сохраняет. В лаборатории полный source rebuild возвращал прежние NPC/UUID
и сериализованные данные, но создавал пустые таймеры.

[NativeTimerCheckpoint](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/NativeTimerCheckpoint.java)
сохраняет значения отдельно от объектов. Семь полей каждого `Timer`:
`value`, `minRestartValue`, `maxValue`, `rate`, `repeating`, `state`, `initialised`.
Есть bounded JSON/BSON round trip, immutable память и scope из world/entity/
operation/source profile. Сохраняются RUNNING/PAUSED/STOPPED и неинициализированное
состояние. ANY — шаблон запроса native API, а не допустимое сохранённое состояние.

Восстановитель меняет поля существующих **целевых** Timer, не заменяет объекты,
на которые ссылаются инструкции новой роли. До первой записи проверяются весь
scope, присутствие компонента, количество/типы всех ячеек и отсутствие alias
одного объекта в нескольких слотах. Отсутствующий Timers и пустой Timers различаются.
Неизвестные подклассы/другие Tickable, null-ячейки, нечисловые/бесконечные значения,
другая схема/артефакт, неизвестные/пропущенные поля и превышение лимитов отклоняются.
Лабораторные пределы — 64 таймера и 64 KiB payload; это не игровые defaults GDD.

Часть нужных полей не имеет public getters/setters. Поэтому это **экспериментальный
адаптер закрытых полей**, а не стабильный Hytale Public API: VarHandle доступ
ограничен точным набором имён/типов Timer и точным SHA-256 серверного JAR 0.7.4:
`23fad4c8d42b73b4139540bbae26ca0b8a43388f1e07e7b423d616e81834fa79`.
Хеширование артефакта выполняется один раз при установке opt-in лаборатории,
вне потока мира; дальнейшие capture/restore не читают диск.
Другой артефакт не получает token доступа. Это не универсальный reflective copier.

## Лабораторный сценарий

Сохранены guards [стенда отказов](stage-0-v07-npc-failure-lab.md): отдельные cwd/
sentinel/world UUID, console-only permission, новое Frozen-существо, точные NPC
object/entity/operation, поток мира, одна попытка spawn. Произвольный UUID нельзя
передать команде. Новое свойство `genesis.compatibilityLabSourceRole` допускает
только `Fox` (по умолчанию), `Wolf_Black`, `Wolf_White`; Gradle-имя —
`-PgenesisCompatibilityLabSourceRole=...`. В обычном run каталог не подходит
для лаборатории, а без opt-in системы/команда не регистрируются.

Новые действия `/genesisnpcfailurelab <action> --world genesis_failure_lab`:

- `timer_seed` — до prepare задаёт различимые значения **новой fixture**, включая
  running/paused/stopped. Не служит действием на ванильном животном игрока.
- `prepare` — дополнительно capture → encode → decode независимой памяти таймеров.
- `timer_status` — на исходной роли сравнивает все поля с baseline.
- `timer_restore` — на активной исходной роли без pending role change восстанавливает
  память, немедленно сверяет все поля и проверяет, что сериализованные компоненты
  до/после **этой записи** не изменились. Иное состояние/роль даёт отказ.

Проверка для каждого профиля одним непрерывным batch:

```text
spawn → timer_seed → prepare → timer_status
enter → return → timer_status → timer_restore
fail_holder → recover → timer_status → timer_restore
fail_ref → recover → timer_status → timer_restore
finish
```

Здесь recover остаётся ограниченным source rebuild. Восстановление памяти —
отдельное явное действие **после** восстановления активной исходной роли.
Это не автоматический coordinator отката и не доказательство состояния непосредственно
внутри DETACHED/HOLDER_ADD/REF_REGISTERED или после RELOADED.

## Результат

**26.10.2026, 0.7.4:** на новых Frozen Fox (4 Timer) и обоих волках (по 5)
все семь полей совпали немедленно после restore: обычный возврат и оба отказа add
с lab-only source rebuild. Тот же NPC/UUID; запись Timer не меняла serialized ECS.
Fixture/marker удалены, лабораторные JVM остановлены. Это raw memory без учёта
прошедшего времени; итог не является полной квалификацией.

## Границы и следующий шаг

Это codec **памяти Timers**, не всего домена TIMERS и не checkpoint RestorationPolicy.
Payload проверяет лабораторный scope, но не удостоверяет actor/права, revision/
binding fingerprint, роль каждого именованного слота или происхождение NPC.
Равное число слотов не доказывает одинаковую семантику между разными builds:
для игрового binding нужны точные pins определения роли и карта имён/слотов.

Время пока не компенсируется: restore возвращает численное состояние capture.
При живом NPC это могло бы сдвинуть cooldown. Нет режима wall clock/offline catch-up,
согласованного времени lifecycle и гарантий сохранения RNG будущих повторов.
Допустимая временная семантика и работа без Frozen ещё TODO. Никакая ячейка
матрицы сохранности автоматически не получает STATE_PRESERVED/Ready.

Другие обнаруженные ограничения exact JAR: `ValueStore.clone()` создаёт пустые
ячейки, `StateSupport.clone()` возвращает тот же объект. Для них, инструкций,
целей, motion controller, подписок/сообщений, чужих компонентов и жизненного
состояния полноценные codec/restore ещё не реализованы. Необходимо продолжить
карту памяти AI и именованных таймеров, определить время, затем собрать scoped
collector/restore с durable checkpoint и проверить все границы контракта v1.

11 новых native JUnit-тестов: ловушка shallow clone; независимый JSON round trip;
сохранение объектов, всех режимов и initialised; сравнение native tick/restart/rate/
clamp; отказ scope/layout/presence до записи; неизвестные/aliased/null/subclass
ячейки; закрытая схема/pins/поля/числа/лимиты; явное отсутствие компенсации времени.
Нормативные GDD/JSON не менялись.
