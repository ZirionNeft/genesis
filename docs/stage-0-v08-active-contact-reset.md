# 0A: активный контакт и обычный reset Wolf/Fox

**Hytale 0.7.7, 18.11.2026.** Для Fox, Wolf_Black и Wolf_White подтверждены проверки
owner/controller и сохранность данных на границах штатной смены роли на том же NPC/UUID;
после возврата обычной роли волки штатно обновляют рабочий leash по лидеру стаи.
**0A IN_PROGRESS, D13 OPEN, Native Ready не выдан.**

## Реализованный путь

[ActiveContactProbe](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/ActiveContactProbe.java)
включается только флагом `genesis.contactResetProbe=true`, точным
`genesis.contactResetWorldId`, sentinel-файлом `.genesis-contact-reset-lab` с тем же
canonical UUID и каталогом `genesis-contact-reset-lab`; команда требует ConsoleSender,
permission `genesis.prototype.compatibility.contactprobe`, WorldThread, точный UUID
и мир `genesis_contact_lab`.

Меняет только новые NPC, созданные командой в данном процессе и сохранённые в закрытой
таблице fixtures; сохранённый/чужой/найденный NPC туда не попадает. Стенд не создаёт
геном, WildCandidateRecord, creatureId, приручение, ownership; Witness прав не даёт.

- `spawn <profile>` — создание активного животного; существующая секция грузится
  с NO_GENERATE/SET_TICKING; проверенная открытая колонна технического мира; перед
  контактом — приземление.
- `coverage_clear|coverage_owner|coverage_controller|coverage_unknown <profile>` —
  состояние изолированного источника стенда (новая fixture — UNKNOWN); версионируется
  через ExternalNpcControl, существует только в стенде.
- `enter <profile>` — штатный `RoleChangeSystem.requestRoleChange` с
  `changeAppearance=false` в техническую `Genesis_ContactProbe_<sourceRole>`; живое
  состояние, без Frozen/reservation/pending role change, InteractionManager без активных
  chains; недышащая среда отклоняет старт. Guards допуска — по
  [authority-контракту](stage-0-v08-control-authority.md): ADMIN_FIXTURE, собственный
  controller, UNOWNED/UNCLAIMED источника стенда, отсутствие native Deployable; та же
  проверка — для focus и reset. При подтверждении роли повторно сверяются версия
  источника, исходный controller и данные NPC; расхождение — controller не публикуется,
  последовательность блокируется.
- `focus <profile>` — закрепляет `GenesisContactActor` на служебной цели, включает
  HeadMotion Watch при неподвижном теле; цель — **NPC-якорь, не Player**; во время
  контакта меняются тестовые данные, ставятся положительный native canary и отложенные
  действия.
- `reset <profile>` — закрывает контакт до запроса возврата исходной роли; штатный
  UNLOAD/LOAD создаёт новую Role с тем же NPC/UUID, старый Ref невалиден; старый
  путь/цель/AI cursor не восстанавливается.
- `status <profile>` — наблюдение без изменения NPC; `queued` отдельно от
  подтверждённого перехода, результат — через Holder/Ref callbacks.

Технические роли — authored DSL с ванильными моделями, не принятый дизайн питомца и не
одна из семи игровых ролей; новых моделей/текстур/клипов нет. Роль/модель и MaxHealth
привязаны к проверенным native-профилям 0.7.7; готовность к подмене ванильных
assets/modpack не заявляется.

## Проверка сохранности текущих данных

## Проверка сохранности текущих данных

[ContactDataSnapshot](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/ContactDataSnapshot.java)
только сравнивает данные; старый снимок не пишется обратно в NPC. Checkpoint — при UNLOAD,
после всех допустимых изменений за время контакта. Сравнение на HOLDER_ADD/REF_REGISTERED:
здоровье, кислород, прочие stats/modifiers, все инвентари, model/scale/bounding box,
остальные поля NPC, независимый witness, неизвестные компоненты/root-поля.

Исключены только RoleName, PathManager, MarkedEntitySupport и ожидаемо движущиеся
Transform/HeadRotation/Velocity; модель/scale и leash не исключаются. Native codec не
пишет LeashPos/LeashHdg/LeashPtch для роли без leash — в диагностике эти поля читаются
из **текущего живого** NPC и канонизируются в сравнительном BSON: это чтение, не
восстановление старой leash-памяти.

Во время контакта HP меняется относительно первоначального, `Ingredient_Fibre`
в hotbar — с 1 на 2;
[ContactPreservationWitness](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/ContactPreservationWitness.java)
меняет progress с 1 на 2, хранит фиксированные deadline/candidateSeed как синтетику;
modifier `other:contact_probe` — +7 к max HP. Проверяется сохранность **новых** значений:
surrogate чужих данных и прогресса, не реальный другой мод и не готовый Genesis store.

На обеих REF_REGISTERED-границах у каждого профиля differences=[], тот же NPC и UUID,
прежние EntityStatMap/Health objects, HP до/после равен, живой без Frozen. Между запросом
очереди и UNLOAD допустимо естественное продвижение времени: BEFORE_DETACH сообщает
такие изменения и фиксирует свежий checkpoint.

Позднее наблюдение: HP штатно регенерирует; исключение узкое — те же map/value objects,
живое состояние, монотонный HP в пределах max, единственный изменённый путь
Health/Value; другие stats/модификаторы и Oxygen не игнорируются (в сценарии Oxygen
стабилен, среда пригодна для дыхания). Это объяснение preset, не универсальный детектор
легитимного лечения.

## Отмена эффектов и обычное поведение

Native canary исполнился в контакте один раз; второй DeferredAction тикал до reset.
После UNLOAD его tick count перестал расти, эффект не исполнился и после исходного
deadline — очистка канала `EntitySupport.deferredActions` штатным `Role.unloaded`,
а не просто отсутствие hit.

Собственный отложенный world callback после закрытия контакта доходит до fence, но
эффекта не применяет. У всех профилей ownEffects=0, suppressed=1, nativeDeferredEffects=0.
После reset цель контакта отсутствует, исходная Role работает, животное движется обычным
образом.

## Результат

| Профиль | Тот же NPC, активен/жив | Holder/Ref: текущие данные | Focus на якоре | Canary/отмена эффектов | Обычное движение после reset |
| --- | --- | --- | --- | --- | --- |
| Fox | PASS | PASS | PASS | PASS | PASS |
| Wolf_Black | PASS | PASS | PASS | PASS | PASS |
| Wolf_White | PASS | PASS | PASS | PASS | PASS |

Целевой server JAR: 0.7.7, SHA-256
`6f87420b524162d27dc7cd734e5575850e5dbf5eb94b659f17d6cac4df932d4d`. Изолированный
localhost-сервер offline без игроков (`/auth status` подтвердил режим); финальный
runtime JAR совпал с `build/libs` побайтово. Логи/миры/UUID и машинный отчёт — в
`run/genesis-contact-reset-lab/`.

`verifyDevelopment` PASS 16.11: **626 JUnit / 39 Python валидатора / 25 reference**,
без ошибок/пропусков. Девять профильных JUnit проверяют точность сравнений, независимость
checkpoint, защиту HP/items/modifiers/leash/opaque/root/dead state, escape путей, clone
witness и строгий scope; runtime-аудит отвергает отсутствие профиля, границы или
положительного canary. Счётчики тестов не являются клиентской приёмкой.

18.11: owner и coverage UNKNOWN, admission отклонялась; на всех трёх профилях команда
блокировала переходы при неподтверждённом контроле и сохранила того же NPC, HP,
инвентарь, модификатор и witness при обеих сменах роли; controller менялся на контактный
и возвращался после подтверждённой регистрации.

## Воспроизведение

1. `./gradlew verifyDevelopment`; новый каталог `run/genesis-contact-reset-lab`; скопировать
   туда технический мир под `universe/worlds/genesis_contact_lab` и JAR под
   `mods/Genesis.jar`; существующий lab/основной мир не перезаписывать. Нужна открытая
   колонна около (-846, 125, 283), опора около Y=121; без секции команда откажет.
2. Новый UUID копии мира согласовать в world config, `.genesis-contact-reset-lab` и
   `-Dgenesis.contactResetWorldId`; server config — Defaults.World=genesis_contact_lab;
   world config — IsAllNPCFrozen=false, IsUnloadingChunks=false; спавнеры отключить.
3. Из lab-каталога запустить JDK 25 с `-Dgenesis.contactResetProbe=true`,
   `-Dgenesis.contactResetWorldId=<UUID>`, `-jar <server-0.7.7.jar>`,
   `--assets <matching-Assets.zip> --bind 127.0.0.1:5522 --auth-mode offline
   --disable-sentry --disable-file-watcher`; вывод — в console.log.
4. Для каждого профиля `genesiscontactprobe <action> <profile> --world
   genesis_contact_lab`: spawn → приземление → status; `control_denied` на enter при
   UNKNOWN, затем coverage_owner и coverage_controller; coverage_clear → enter →
   REF_REGISTERED → status; coverage_unknown → отказ на focus и reset; coverage_clear →
   focus → ~3 с → status → reset **до 5 с после focus** → REF_REGISTERED → status →
   ≥6 с → status.
5. Из корня репозитория:

```sh
python3 -B tools/audit_contact_reset_probe.py run/genesis-contact-reset-lab/console.log
```

Exit 0 — только technicalScenarioPass; NativeReady и realPlayerFocusVerified остаются
false. После проверки остановить сервер штатной `stop`.

## Почему меняется leash волков

На 0.7.7 сопоставлены снимки REF_REGISTERED и записи JDI тех же объектов Fox,
Wolf_Black и Wolf_White. У обоих волков исходный leash совпадал на границе reset
и при первом наблюдении после него. Примерно через две секунды тот же объект получал
новую позицию и направление по цепочке `ActionTimeout.execute` →
`ActionSetLeashPosition.execute` → `setLeashPosition` → `NPCEntity.setLeashHeading`;
при записи у обоих волков `toTarget=true`, `toCurrent=false`. В поставляемом
`Template_Predator` действие берёт Transform видимого `FlockLeader` и пишет его
координаты и поворот в рабочий leash; Wolf_Black использует этот шаблон, Wolf_White
наследует роль Wolf_Black.

Это штатная работа восстановленной роли: потери leash на границе передачи управления
не обнаружено, исправление reset не требуется. Рабочие `LeashPos/LeashHdg/LeashPtch`
могут сериализоваться, но их значение обновляет обычный AI. Постоянную точку Genesis
для ReturnHome нужно хранить отдельно; она не реализована, и эта проверка не
квалифицирует сохранность постоянных ограничений сторонних модов. Для воспроизведения
сопоставить идентичность экземпляра и leash на REF_REGISTERED со стеком и значениями
`toTarget/toCurrent` при вызове `NPCEntity.setLeashHeading`. Автоматический BSON-аудит
остаётся строгим: без сведений о вызывающем коде он помечает позднее расхождение как
INCONCLUSIVE; снимки HOLDER_ADD/REF_REGISTERED по-прежнему требуют точного совпадения
leash. Локальные логи и трасса — в игнорируемом `run/`.

## Осталось до игрового допуска

[Переход с 0.7.4](hytale-0.7.7.md) проверен отдельно; [Frozen
restart/unload/load](stage-0-v08-lifecycle-077.md) повторены на 0.7.7 отдельным
сценарием. Клиент и lifecycle активной попытки контакта не проверены.

Реестр доверенных источников, native actor/permission collector и async Before реализованы:
[контракт](stage-0-v08-control-authority.md); там же — инварианты допуска и причины
отказов. Status дополнительно проверяет ADMIN_FIXTURE, смену своего controller и ревизии;
внешнее покрытие остаётся UNKNOWN, admission отклоняется. Открыты: реальный Player/клиент,
явный игровой контакт, внешнее покрытие в игре, durable Genesis ledger, динамические
buffs/чужие подписки/постоянные native timers, контакт в бою и на границе damage/death,
запоздалые атаки/другие каналы эффектов, ошибки Holder/Ref add, unload/reload/crash.
Движение/внешние импульсы не квалифицируются исключением Transform/Velocity из
BSON-сравнения; активный reset после отказа add не доказан прежним Frozen rebuild.

Probe не выполняет игровой adopt/release, не связывает TamingResolver со store, не выдаёт
`RestorationPolicy.Ready`, не меняет отказ NpcAdmissionProbe; bare native store —
NOT_QUALIFIED. Дальше: квалификация недостающих источников/версий, долговечная
сессия/lease с operationId/CAS/outbox, listeners/integrations и клиент.
