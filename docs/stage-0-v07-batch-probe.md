# 0A: общий прогон технического стенда Fox

Исторический протокол 0.7.4. Текущие результаты трёх профилей —
[Frozen lifecycle 0.7.7](stage-0-v08-lifecycle-077.md).

Дата: **25.10.2026**, Hytale **0.7.4**. **PASS в описанных границах;
0A IN_PROGRESS, D13 OPEN.**

Сборку и проверки чистого ядра/каталогов теперь можно запускать одной командой:

```sh
./gradlew verifyDevelopment --console=plain
```

Задача объединяет `build`, `verifyPluginJar`, `testGddCatalogValidator` и
`verifyGddCatalogs`. Нужны JDK 25 и Python 3.10+; `pythonExecutable` поддерживается
как раньше. Сервер/клиент задача не запускает. Итог проверок — в
[плане](implementation-plan.md).

## Что объединено в живом сценарии

Один субъект и один operation проходят всю цепочку: baseline → marker → другая
роль → сохранение/stop/start → загрузка секции → естественный UNLOAD/повторный
LOAD → возврат в Fox → сравнение/удаление marker → сохранение.

Цель — командно созданная Frozen Fox с явно заданными world/entity UUID.
Для повтора определить существующую 3D-секцию по позиции NPC (размер 32).
Копия NPC/геном/приручение/ownership не создаются. Техническая Variant
`Genesis_CompatibilityFox` наследует Fox без Modify, модель/rig прежние.

В [консольный стенд](stage-0-v07-role-marker-probe.md) добавлены:

- `verify`: сравнение с marker baseline в Fox или Genesis_CompatibilityFox;
  допускается ровно соответствующее значение NPC.RoleName. При любом другом
  расхождении marker остаётся, выводится отказ и список ключей.
- `load --sectionX X --sectionY Y --sectionZ Z [--then ACTION]`: нативная загрузка
  существующей секции с `NO_GENERATE | SET_TICKING`; без генерации ландшафта,
  принудительной выгрузки или `chunk forcetick`. По умолчанию ACTION — status;
  также разрешены begin/enter/return/verify/finish.

Загрузка асинхронная, лимит ожидания 15 секунд на копии future; tick не ждёт
диск/future. Таймаут не отменяет нативную загрузку, но запрещает последующее
действие. Завершение/действие выполняются через executor мира, с новым UUID lookup
и прежними world/thread/Frozen/NPC/reservation/scope guards. Успех загрузки
секции сам по себе не означает успех проверки сущности.

Без игрока секция может естественно выгрузиться примерно через семь секунд;
повторный запрос уже активной секции не гарантирует новый срок. Поэтому действие
`--then` выполняется **в том же callback мира**, что и завершение загрузки.
Это устраняет промежуток между двумя консольными командами. `queued` по-прежнему
не подтверждает завершённую смену роли: следующий verify — отдельная точка.
Opt-in/точные UUID и ConsoleSender.INSTANCE обязательны, как в исходном стенде.

## Протокол повторения

Запустить сервер с `genesisCompatibilityRoleProbe=true` и явно заданными UUID
fixture (флаги в исходном документе). Значения секции ниже относятся только к
описанной Fox; для нового субъекта сначала проверить его позицию/идентичность.
Каждый шаг выполнять после успешного результата предыдущего, не вставлять всю
последовательность команд без ожидания.

| Шаг | Команда / свидетельство |
| --- | --- |
| Исходное состояние | `genesisroleprobe load --world default --sectionX <X> --sectionY <Y> --sectionZ <Z>`; Fox, unarmed; отдельный native entity dump |
| Marker | Та же load-команда с `--then begin`; записать operation и отдельный dump |
| Переход | `--then enter`, затем `--then verify`; новая роль, прежний operation, весь marker совпадает |
| Диск | `world save --world default --confirm`, дождаться завершения; штатный `stop`, повторный runServer с теми же настройками |
| После запуска | `load … --then verify`; прежний UUID/operation, другая роль и снимок; вход игрока не требуется |
| Выгрузка | Без игрока дождаться естественного UNLOAD; status без load даёт fixture_not_loaded; logpoint подтверждает EntitySection/SectionUnloadingSystem |
| Повторный LOAD | `load … --then verify`; native dump равен снимку другой роли до restart, marker побайтово сохранён |
| Возврат | `load … --then return`, затем `load … --then verify`; Fox, прежний operation; отдельный dump равен armed baseline |
| Очистка | `load … --then finish`; snapshot equal, свой marker удалён; отдельный native dump равен исходному до begin |
| Сохранение | `world save --world default --confirm`, дождаться завершения |

`load …` означает ту же полную команду с world/sectionX/sectionY/sectionZ.
Native dump: `entity dump --entity <fixture-uuid> --world default`.
Из-за естественной выгрузки отдельный dump может потребовать новой загрузки.
Учитывать только dump после последнего соответствующего CommandManager-запроса;
`not found` не позволяет брать предыдущий снимок из журнала.

## Результат

**25.10.2026, 0.7.4: PASS для Frozen Fox.** Одна операция сохранила точный marker
через alias-role cycle, штатный restart и естественный EntitySection UNLOAD/LOAD
без повторного входа игрока. Все действия — в WorldThread/storeThread=true.
Независимые полные dumps подтвердили entered=reloaded, armed=returned,
baseline=final; после очистки marker отсутствует. Логи/дампы — локально в `run/`.
Сравнение сериализации не квалифицирует полный runtime rollback AI.

## Оставшаяся матрица 0A

| Пакет | Статус и зависимость |
| --- | --- |
| UUID/роль/свой marker/штатный restart/EntitySection UNLOAD-LOAD/очистка | PASS для одной Frozen Fox в этом прогоне |
| Волк и остальные исходные виды | Серверный цикл обоих wolf fixture PASS: [матрица и свидетельства](stage-0-v07-species-probes.md); клиент/возраст и прочие десять видов TODO |
| Обычный reset AI/другой rig | Отказы add исследованы в lab; проверенный игровой reset и binding qualification TODO; точная временная память AI не требуется по контракту v2 |
| Принятие/освобождение того же NPC, чужой controller/права | TODO: явный контракт авторизации и контроллеров; marker ownership не доказывает |
| Store/CAS/outbox/crash recovery | TODO этапа 2A; штатный restart ECS не заменяет эти гарантии |
| HP/урон/скорость/команды/езда/груз/свои и чужие modifiers | TODO проверок 0A перед 2D |
| UI/игровая авторизация/анализ и клиентская приёмка | TODO соответствующих действий/ассетов; сборка не заменяет игру |

Эти пакеты можно собирать в следующие общие сеансы после подготовки зависимостей.
Текущий результат не является приёмкой всей 0A или игры v0.7.
