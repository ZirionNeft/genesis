# 2A: возобновление сохранённой сессии приручения

**DONE 16.11.2026: механизм допуска и исключительного продолжения в SQLite.**
Этап 2A остаётся IN_PROGRESS: настоящий Player, native права/контакт, расход корма
и согласование ECS со store ещё не приняты. Это возобновление прежней ACTIVE
попытки. [Новая попытка после INTERRUPTED](stage-2a-taming-retry.md) — отдельный
переход; FAILED и автоматическое управление NPC здесь не поддерживаются.

## Поведение и границы

`NpcControlRuntime.resume` использует сохранённые session/candidate/actor и NPC identity,
а факты заново собирает существующий native collector на executor мира.
SQLite не заполняет неизвестные provenance/owner/controller, версии прав/subject,
возраст или RestorationPolicy.Ready. Неизвестные данные, другой actor, терминальная
сессия, недоступный store, veto/ошибка/timeout Before дают отказ. Сохранённый успешный
допуск не является разрешением после перезапуска.

[SessionResumeCoordinator](../src/main/java/dev/ifelse/zirion/genesis/persistence/taming/SessionResumeCoordinator.java):

1. Читает прежнюю ACTIVE сессию и кандидата. Генератор/RNG не вызываются;
   contactSeed, retained rules/config, trust/fear/uses/turns, даты и extensions сохраняются.
2. Запускает ContactAdmission.prepare: права, доверенные источники, конфигурация,
   доступность и Before; первоначальный и повторный сбор идут на executor мира.
3. Закрепляет PENDING claim атомарным CAS runtime/candidate/session/slot/lease.
4. Повторяет admission после SQL; только затем меняет claim на ACTIVE.
5. Ещё раз проверяет admission после активации и выдаёт закрытый in-memory handle.
   Claim/activate меняют только технические ревизии, не игровой State.

Отказ после захвата освобождает **только собственную точную версию** claim.
Ошибка cleanup не скрывается; более поздний победитель никогда не освобождается
старым handle. При отказе возобновления игровой прогресс не сбрасывается.
Ни один из этих переходов не применяет AI, не делает adopt, не списывает предметы
и не публикует игровые эффекты в outbox.

`StorageRuntime.ResumedSession.save` повторяет допуск до записи и после неё,
проверяет lease/session CAS и неизменность контекста/seed; успешный ход выдаёт новый
handle. Старый handle больше не может писать или освобождать новый.
Это запись доверенного серверного снимка; реальные Facts, резерв и списание корма
ещё должны войти в игровую транзакцию. Если права изменились во время SQL и финальная
проверка отказала, уже зафиксированный State сохраняется, handle не выдаётся,
claim освобождается; эффекты NPC/еды не выполняются. Повторное чтение не перебрасывает ход.

Все runtime-вызовы проходят READY gate/drain `StorageRuntime`; после начала shutdown
новые resume/save/release отклоняются. Borrowed repository и прямой coordinator —
внутренние primitives доверенного server-кода, не Public API или sandbox для Java-модов.
Обычный managed repository.save принимает только сессии, созданные этим запуском;
восстановленная запись, повтор begin receipt или наличие resume fence требуют coordinator.

## Постоянные форматы и конкуренция

Storage schema остаётся **1**. Добавлены закрытые operational envelopes
`genesis:storage_runtime@1` и `genesis:taming_resume_lease@1`, строгий bounded binary
codec; candidate/session форматы и генетика не меняются. Неизвестный формат — отказ
без перезаписи. Lease содержит runtime epoch, claim/session/candidate/actor и фазу
PENDING/ACTIVE/RELEASED; токен admission/handle не сериализуется.

Каждый владеющий OS lock StorageRuntime до READY атомарно записывает новый runtime
epoch. В том же store прежние PENDING/ACTIVE claim остаются для проверки, но больше
не дают права писать. Новый запуск заменяет их только после нового admission.
Загрузка не удаляет lease и не обнуляет сессию. Ошибка boot fence даёт FAILED,
пустой запасной store не создаётся. openRuntime вызывается один раз на открытие
под эксклюзивным lock, не на каждый запрос.

Слот кандидата и CAS не допускают двух продолжений, в том числе при одинаковом
request ID. Проигравший получает отказ и должен перечитать состояние. Повтор старого
request не восстанавливает capability из journal; для нового допуска нужен новый ID.
Управляющие SQL-переходы не являются RNG/игровыми событиями. Общий runtime CAS может
отклонить также одновременные операции разных сессий; прозрачного retry допуска нет.

После явного release можно заново запросить допуск в том же запуске. После аварии
между SQL и выдачей handle остаточный claim закрывает попытку до перезапуска;
автоматического timeout-steal/продления/disconnect grace пока нет. Повторный запуск
восстанавливает доступность через новый epoch. INTERRUPTED сохраняет слот до
[явного retry](stage-2a-taming-retry.md) с cooldown/trust и свежими фактами.
FAILED/SUCCEEDED этим переходом не открываются.

## Проверка

`verifyDevelopment` PASS: **693 JUnit / 39 Python валидатора / 25 reference**, без
ошибок/пропусков. [16 профильных проверок](../src/test/java/dev/ifelse/zirion/genesis/persistence/taming/SessionResumeTest.java)
покрывают конкурирующие resume/duplicate request и ходы, устаревшие handles/epoch,
PENDING после аварийного обрыва цепочки, отказ до/после активации, неизвестные/отозванные
права, смену authorization revision, Before timeout, actor/terminal/runtime scope,
невозможность обойти admission через старый begin receipt и shutdown gate.

[Три независимые JVM](../src/test/java/dev/ifelse/zirion/genesis/persistence/taming/ResumeRestartWorker.java)
открывают store через настоящий StorageRuntime, оставляют ACTIVE claim между
процессами, проверяют отказ неизвестным правам и новый допуск, продолжают со второго
хода и затем проверяют точное равенство State/context/contactSeed/генома.
Положительные authority/restoration факты синтетические; native Player не квалифицирован.

На изолированном **Hytale 0.7.7** повторные старты/остановки той же базы через
GenesisPlugin дали PASS: прежние session/context/seed/прогресс, отказ неизвестным
правам, свежий допуск после оставленного ACTIVE claim и отказ второму захвату.
Shutdown: CLOSED/drained=true, exit 0. Права и executor коллектора синтетические;
это серверная проверка storage/resume, не native Player/контакта.
[Test-only companion](../src/test/java/dev/ifelse/zirion/genesis/persistence/taming/StorageResumeServerHarness.java)
не входит в Genesis JAR и не читает/изменяет живых NPC или предметы.
Логи/БД — в игнорируемом run/genesis-lifecycle-077-lab; пользовательские базы не затрагивались.

Следующее: доверенные native/external источники и полный Player/subject/permission
контракт, предметные резервы/debit, native fear/cooling и повторы после обычного поражения,
передача управления тем же NPC, ECS outbox/reconciliation и crash на игровых границах.
[План](implementation-plan.md).
