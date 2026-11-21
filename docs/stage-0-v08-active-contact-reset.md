# 0A: активный контакт и обычный reset Wolf/Fox

**Hytale 0.7.7, 18.11.2026.** Для Fox, Wolf_Black и Wolf_White подтверждены
проверки owner/controller и сохранность данных на границах штатной смены роли
на том же NPC/UUID. После возврата обычной роли волки штатно обновляют рабочий
leash по лидеру стаи. **0A IN_PROGRESS, D13 OPEN, Native Ready не выдан.**

## Реализованный путь

[ActiveContactProbe](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/ActiveContactProbe.java)
включается только флагом `genesis.contactResetProbe=true`, точным
`genesis.contactResetWorldId`, sentinel-файлом `.genesis-contact-reset-lab`
с тем же canonical UUID и рабочим каталогом с именем `genesis-contact-reset-lab`.
Команда требует ConsoleSender, permission `genesis.prototype.compatibility.contactprobe`,
WorldThread, точный UUID и имя мира `genesis_contact_lab`.

Изменяются только новые NPC, созданные этой командой в данном процессе и
сохранённые в закрытой таблице fixtures. Сохранённый/чужой/просто найденный NPC
в неё не попадает. Стенд не создаёт геном, WildCandidateRecord, creatureId,
приручение или ownership. Witness не даёт никаких прав.

- `spawn <profile>` — одна попытка создания активного животного для профиля;
  существующая секция загружается с NO_GENERATE/SET_TICKING. Используется проверенная
  открытая колонна технического мира; перед контактом животному дают приземлиться.
- `coverage_clear|coverage_owner|coverage_controller|coverage_unknown <profile>`
  выбирает состояние изолированного источника. Новая fixture начинается с UNKNOWN.
  Этот источник версионируется через ExternalNpcControl и существует только в стенде.
- `enter <profile>` — штатный `RoleChangeSystem.requestRoleChange` с
  `changeAppearance=false` в техническую `Genesis_ContactProbe_<sourceRole>`.
  Проверяются живое состояние, отсутствие Frozen/reservation/pending role change,
  наличие InteractionManager и отсутствие активных chains. В опасной среде,
  где NPC не может дышать, начало контакта отклоняется. Это guards стенда,
  дополнительно требуются ADMIN_FIXTURE, текущий собственный controller, явные
  UNOWNED/UNCLAIMED от источника стенда и отсутствие native Deployable.
  Та же проверка применяется к focus и reset. При подтверждении новой роли ещё раз
  сверяются версия тестового источника, исходный controller и данные NPC.
  При расхождении новый controller не публикуется и последовательность блокируется.
- `focus <profile>` — отдельное явное действие: закрепляет `GenesisContactActor`
  на служебной цели и включает HeadMotion Watch при неподвижном теле. Цель —
  **NPC-якорь, не Player**. Во время контакта меняются тестовые текущие данные,
  ставятся положительный native canary и отложенные действия.
- `reset <profile>` — закрывает собственный контакт до запроса возврата исходной
  обычной роли. Штатный UNLOAD/LOAD создаёт новую Role, сохраняя тот же NPC/UUID;
  старый Ref невалиден. Точный старый путь/цель/AI cursor не восстанавливается.
- `status <profile>` — наблюдение/сравнение, без изменения NPC. `queued` отдельно
  от подтверждённого перехода; результат подтверждается Holder/Ref callbacks.

Технические роли — небольшой authored DSL с ванильными моделями, не принятый
дизайн питомца и не одна из семи игровых ролей. Новых моделей/текстур/клипов нет.
Роль/модель и MaxHealth привязаны к проверенным native-профилям 0.7.7; готовность
к произвольной подмене ванильных assets/modpack не заявляется.

## Проверка сохранности текущих данных

[ContactDataSnapshot](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/ContactDataSnapshot.java)
только сравнивает данные; старый снимок никогда не записывается обратно в NPC.
Checkpoint берётся непосредственно при UNLOAD, после всех допустимых изменений
за время контакта. Сравнение на HOLDER_ADD/REF_REGISTERED включает здоровье,
кислород и прочие stats/modifiers, все инвентари, model/scale/bounding box,
остальные поля NPC, независимый witness и неизвестные компоненты/root-поля.

Явно исключены только RoleName, PathManager, MarkedEntitySupport и ожидаемо
движущиеся Transform/HeadRotation/Velocity. Модель/scale и leash не исключаются.
Native codec условно не записывает LeashPos/LeashHdg/LeashPtch для роли без leash;
поэтому эти поля в диагностике читаются из **текущего живого** NPC и канонизируются
в сравнительном BSON. Это чтение, не восстановление старой leash-памяти.

Во время контакта HP меняется относительно первоначального, количество настоящего
`Ingredient_Fibre` в hotbar — с 1 на 2. Отдельный codec
[ContactPreservationWitness](../src/main/java/dev/ifelse/zirion/genesis/prototype/compatibility/ContactPreservationWitness.java)
меняет progress с 1 на 2 и хранит фиксированные deadline/candidateSeed как
синтетические независимые данные; modifier `other:contact_probe` остаётся +7 к max HP.
Проверяется сохранность **новых**, а не исходных значений. Это surrogate чужих данных
и прогресса, а не проверка реального другого мода или готовый Genesis store.

На обеих REF_REGISTERED-границах у каждого профиля: differences=[], тот же
NPC и UUID, прежние EntityStatMap/Health objects, HP до/после равен, живой и без Frozen.
Между запросом очереди и UNLOAD разрешено естественное продвижение времени:
BEFORE_DETACH сообщает такие изменения, затем фиксирует свежий checkpoint.

В позднем наблюдении HP штатно регенерирует. Исключение для этого наблюдения
узкое: те же map/value objects, живое состояние, монотонный HP в пределах max,
единственный изменённый путь — Health/Value. Другие stats/модификаторы и Oxygen
не игнорируются. В принятом сценарии Oxygen стабилен и среда пригодна для дыхания.
Это объяснение данного контролируемого preset, не универсальный детектор легитимного лечения.

## Отмена эффектов и обычное поведение

Native canary исполнился один раз в контакте; второй DeferredAction действительно
тикал до reset. После UNLOAD его tick count перестал расти, эффект не исполнился
и после исходного deadline. Это подтверждает очистку проверенного канала
`EntitySupport.deferredActions` штатным `Role.unloaded`, а не просто отсутствие hit.

Собственный отложенный world callback после закрытия контакта доходит до fence,
но не применяет эффект. У всех профилей ownEffects=0, suppressed=1,
nativeDeferredEffects=0. После reset target контакта отсутствует, исходная Role
работает и положение животного меняется обычным движением.

## Результат

| Профиль | Тот же NPC, активен/жив | Holder/Ref: текущие данные | Focus на якоре | Canary/отмена эффектов | Обычное движение после reset |
| --- | --- | --- | --- | --- | --- |
| Fox | PASS | PASS | PASS | PASS | PASS |
| Wolf_Black | PASS | PASS | PASS | PASS | PASS |
| Wolf_White | PASS | PASS | PASS | PASS | PASS |

Целевой server JAR: версия 0.7.7, SHA-256
`6f87420b524162d27dc7cd734e5575850e5dbf5eb94b659f17d6cac4df932d4d`.
Изолированный localhost-сервер работал offline без игроков; `/auth status`
подтвердил этот режим. Финальный runtime JAR совпал с итоговым build/libs побайтово.
Логи/миры/UUID и машинный отчёт находятся локально в `run/genesis-contact-reset-lab/`.

На проверке 16.11 `verifyDevelopment` PASS: **626 JUnit / 39 Python валидатора / 25 reference**,
без ошибок/пропусков. Девять профильных JUnit проверяют точность сравнений, независимость
checkpoint, защиту HP/items/modifiers/leash/opaque/root/dead state, escape путей,
clone witness и строгий scope. Runtime-аудит отвергает отсутствие профиля, границы
или положительного canary. Счётчики тестов не являются клиентской приёмкой.

## Воспроизведение

1. Собрать `./gradlew verifyDevelopment`. Создать новый изолированный каталог
   `run/genesis-contact-reset-lab`, скопировать туда подготовленный технический мир
   под `universe/worlds/genesis_contact_lab` и JAR под `mods/Genesis.jar`.
   Существующий lab/основной мир не перезаписывать. Понадобится готовая открытая
   колонна около (-846, 125, 283), опора около Y=121; без секции команда откажет.
2. Выбрать новый UUID для копии мира, согласовать native UUID в world config,
   `.genesis-contact-reset-lab` и `-Dgenesis.contactResetWorldId`. В server config
   задать Defaults.World=genesis_contact_lab. В world config: IsAllNPCFrozen=false,
   IsUnloadingChunks=false; отключить естественные спавнеры для изоляции.
3. Из lab-каталога запустить JDK 25 с `-Dgenesis.contactResetProbe=true`,
   `-Dgenesis.contactResetWorldId=<UUID>`, `-jar <server-0.7.7.jar>`,
   `--assets <matching-Assets.zip> --bind 127.0.0.1:5522 --auth-mode offline
   --disable-sentry --disable-file-watcher`; консольный вывод сохранить в console.log.
4. Для каждого fox/wolf_black/wolf_white в консоли выполнить
   `genesiscontactprobe <action> <profile> --world genesis_contact_lab`:
   spawn → дождаться создания/приземления → status. Проверить `control_denied`
   на enter при UNKNOWN, затем при coverage_owner и coverage_controller.
   Выставить coverage_clear → enter → дождаться REF_REGISTERED → status.
   Выставить coverage_unknown и проверить отказ на focus и reset.
   Вернуть coverage_clear → focus → около 3 с → status → reset **до 5 с после
   focus** → дождаться REF_REGISTERED → status → не менее 6 с → status.
5. Из корня репозитория проверить лог:

```sh
python3 -B tools/audit_contact_reset_probe.py run/genesis-contact-reset-lab/console.log
```

Exit 0 означает только technicalScenarioPass. NativeReady и realPlayerFocusVerified
остаются false. После проверки остановить сервер штатной `stop`.
В проверке 18.11 игровые owner и coverage оставались UNKNOWN, а gameplay
admission отклонялся. На всех трёх профилях команда блокировала переходы при
неподтверждённом контроле и сохранила того же NPC, HP, инвентарь, модификатор
и witness при обеих сменах роли. Прежний controller менялся на контактный и
возвращался после подтверждённой регистрации.

## Почему меняется leash волков

На Hytale 0.7.7 сопоставлены снимки REF_REGISTERED и записи JDI для тех же
объектов Fox, Wolf_Black и Wolf_White. У обоих волков исходный leash совпадал
на границе reset и при первом наблюдении после него. Примерно через две секунды
тот же объект получил новую позицию и направление по цепочке
`ActionTimeout.execute` → `ActionSetLeashPosition.execute` →
`setLeashPosition` → `NPCEntity.setLeashHeading`. При записи у обоих волков
`toTarget=true`, `toCurrent=false`. В поставляемом `Template_Predator` это
действие берёт Transform видимого `FlockLeader` и пишет его координаты и поворот
в рабочий leash. Wolf_Black использует этот шаблон, Wolf_White наследует роль Wolf_Black.

Это штатная работа восстановленной роли. Потери leash на границе передачи управления
не обнаружено. Исправление reset не требуется. Рабочие `LeashPos/LeashHdg/LeashPtch`
могут сериализоваться, но их значение обновляет обычный AI. Постоянную точку
Genesis для ReturnHome нужно хранить отдельно. Она пока не реализована, и эта
проверка не квалифицирует сохранность постоянных ограничений сторонних модов.

Для воспроизведения сопоставить идентичность экземпляра и leash на REF_REGISTERED
со стеком и значениями `toTarget/toCurrent` при вызове `NPCEntity.setLeashHeading`.
Автоматический BSON-аудит остаётся строгим: без сведений о вызывающем коде он
помечает позднее расхождение как INCONCLUSIVE. Снимки HOLDER_ADD/REF_REGISTERED
по-прежнему требуют точного совпадения leash. Локальные логи и трасса находятся
в игнорируемом `run/`.

## Осталось до игрового допуска

[Переход с 0.7.4](hytale-0.7.7.md) проверен отдельно;
[Frozen restart/unload/load](stage-0-v08-lifecycle-077.md) повторены на 0.7.7
отдельным сценарием. Клиент и lifecycle активной попытки контакта ещё не проверены.

Реестр доверенных источников, native actor/permission collector и async Before
реализованы: [контракт](stage-0-v08-control-authority.md). Status дополнительно
проверяет ADMIN_FIXTURE, смену своего controller и ревизии; внешнее покрытие остаётся
UNKNOWN, admission отклоняется. Реальный Player/клиент и явный игровой контакт,
подключение источника внешнего покрытия в игре и durable Genesis ledger,
динамические buffs/чужие подписки/
постоянные native timers, контакт в бою и на границе damage/death, запоздавшие
атаки/другие каналы эффектов, ошибки Holder/Ref add, unload/reload/crash ещё требуют
проверок и координатора. Движение/внешние физические импульсы не квалифицируются
одним исключением Transform/Velocity из BSON-сравнения. Неизвестные факты не дают
права начинать контакт. Активный reset после отказа add не доказан прежним Frozen rebuild.

Этот probe не выполняет игровой adopt/release, не связывает TamingResolver со store,
не выдаёт RestorationPolicy.Ready и не меняет отказ NpcAdmissionProbe. Политика
bare native store остаётся NOT_QUALIFIED. Следующий шаг — квалификация недостающих
источников/версий и долговечная сессия/lease с operationId/CAS/outbox,
проверка listeners/integrations и клиента.
