# 2A: кандидат и сессия приручения в SQLite

**DONE 16.11.2026 для типизированного хранения и восстановления после перезапуска
процесса. Этап 2A IN_PROGRESS.** [Bootstrap SQLite](stage-2a-storage-bootstrap.md) реализован; реальный контакт/права,
резерв и расход предметов, adopt и ECS reconciliation ещё не подключены.
Спецификации, генетические версии и GEN1 не изменены.

## Записи и восстановление

[TamingRepository](../src/main/java/dev/ifelse/zirion/genesis/persistence/taming/TamingRepository.java)
работает поверх [StateLedger/SQLite](stage-2a-sqlite-ledger.md). Это внутренний
серверный API; геном, seed и temperament scale не являются публичным паспортом
или клиентскими входами. Codec/replay выполняются через заданный background executor,
SQL — через worker ledger. Не делать get/join на tick.

| Запись | Содержимое и ограничения |
| --- | --- |
| genesis:wild_candidate | Устойчивая provider/world/entity identity, candidateId, founder, affinity, seed, версии и входы replay, полный геном, историческая форма, opaque extensions |
| genesis:taming_session | sessionId/candidateId/actorId, полный retained Context/State, trust/fear/turns/uses/outcome, contactSeed, updatedAt, абсолютный retryAt, retainedTrust и extensions |
| genesis:taming_session_slot | Единственная текущая сессия кандидата; sessionId глобально уникален отдельным ключом |

Кандидат хранит **исходные байты всех семи документов**, ARCANA policy/config revision
и явную полную таблицу wild distribution с её fingerprint. Текущие defaults при
чтении не подставляются. Декодер повторно проверяет bundle/registries, политику и
wild replay, затем сравнивает восстановленные геном и форму с сохранёнными.
Seed не заменяется новым; replay служит проверкой прежнего результата.
Каждый кандидат содержит собственный архив документов; общая дедупликация архивов
может быть добавлена только с явным переходом формата, здесь она не реализована.

Сессия сохраняет фактические policy/config revision и генетический fearGainScale.
Rules восстанавливаются из закреплённого архива кандидата с проверкой reference/hash,
семейства, TEMPER и SHA-256 полного снимка кандидата. Reload живой конфигурации не
переписывает существующую сессию. Недоступные/неподдержанные определения дают ошибку,
без fallback или пересоздания кандидата.

Payload formats: `genesis:wild_candidate_snapshot@1`, `genesis:taming_session_snapshot@1`,
`genesis:taming_session_slot@1`. Это отдельные закрытые binary schemas, не GEN1 и
не genetic v1. SQLite schema остаётся 1. Декодеры ограничивают размер/число полей,
проверяют UTF-8, версии, дубликаты, числовые границы и отсутствие trailing bytes.
Неизвестные extensions с ID/версией сохраняются побайтово и читаются как opaque;
зависимые begin/save отклоняются. Неизвестный envelope не переписывается.

## Повторы, конкуренция и переходы

`observe` сначала проверяет journal и существующую NPC identity. Supplier генерации
вызывается только при отсутствии кандидата. Конкурентные первые наблюдения оставляют
один candidateId/seed/геном; проигравший читает победившую запись. Новый seed, другой
предложенный ID или policy при повторном наблюдении не заменяют существующие данные.
Несовпадение NPC/founder либо actor/action/intent под прежним operationId — ошибка.
Наблюдение не создаёт owner/provenance, не открывает знания игрока и не меняет NPC.

`begin` атомарно создаёт session и слот кандидата с CAS его aggregate revision.
Второй actor/параллельный begin не создаёт вторую сессию или частичный слот.
`save` проверяет ожидаемую ревизию, immutable session/candidate/actor/context,
монотонность времени и счётчиков и терминальность; затем атомарно сохраняет сессию
и CAS fences кандидата/слота. Байты генетического снимка не меняются; aggregate
revision увеличивается при изменении сессии, не при чтении.

Это сохранение **доверенных серверных снимков**, а не полная валидация игрового хода:
численный ход производит TamingResolver, настоящие Facts/Before/ресурсы проверяет
[coordinator возобновления](stage-2a-taming-resume.md); игровые ресурсы/ECS ещё TODO. Сохранённый food turn не является доказательством списания еды.
Репозиторий не выполняет игровые эффекты и не отправляет adopt в outbox.

Повтор operationId возвращает первоначальный receipt даже после дальнейших ходов.
При потерянном ответе/concurrent duplicate выполняется lookup. Для save абсолютные
updatedAt/retryAt не входят в retry identity: повтор записи прерывания возвращает
исходный deadline, а не переносит его на новое now. Изменение численного состояния
или scope не маскируется под повтор.

Прерывание хранит текущий fear/counters, тот же contactSeed, retainedTrust по resolver
и deadline по сохранённым Rules. Кривая охлаждения не придумана. `loadSession` и
`currentSession` возвращают `requiresFreshAdmission=true` даже для ACTIVE/SUCCEEDED:
чтение записи не возобновляет AI и не создаёт питомца. После terminal state слот
переключается только [явным retry INTERRUPTED](stage-2a-taming-retry.md) после
проверки deadline, текущей тревоги и прав. Повторы после FAILED ещё не реализованы.
Нельзя обходить это новым ID.

## Проверка

`verifyDevelopment` PASS: **693 JUnit / 39 Python валидатора / 25 reference**,
без ошибок/пропусков. [20 профильных тестов](../src/test/java/dev/ifelse/zirion/genesis/persistence/taming/TamingRepositoryTest.java)
проверяют replay/raw documents, полный round-trip, конкурентные observe/begin,
actor/NPC/species scope, stale CAS, коллизии sessionId и rollback слотов, сохранность
extensions и отказ зависимым операциям, неизвестные schemas/испорченные payload,
неизменный deadline, config reload и сохранение SUCCEEDED без игровых эффектов.

[Процессный тест](../src/test/java/dev/ifelse/zirion/genesis/persistence/taming/TamingStoreRestartWorker.java)
запускает три независимые JVM на одном SQLite-файле:

1. Создание кандидата и сессии, запись первого хода, close/завершение процесса.
2. Открытие существующей базы: прежний seed/геном, trust/fear/counters и следующий
   cue; запись следующего хода и прерывания, close/завершение процесса.
3. Ещё одно открытие: точные исходные contactSeed, interrupted State, retainedTrust
   и абсолютный retryAt; генератор нового кандидата не вызывается.

Числа хода в тесте относятся к нормативному примеру; Facts синтетические,
игрок/еда/NPC не участвуют. Этот процессный тест не является Hytale server restart сценарием;
[Отдельный server restart с plugin lifecycle](stage-2a-storage-bootstrap.md) также проверен.
Оба сценария не подтверждают crash в середине игрового контакта. Аварийные JVM-тесты атомарного
SQL commit остаются в базовом ledger suite. Базы/логи процессов — в build/tmp,
пользовательские данные не изменены.

## Следующая работа

Bootstrap и [resume ACTIVE с новым admission/lease](stage-2a-taming-resume.md) готовы.
Retry INTERRUPTED с cooldown/retainedTrust и прежними seed/геномом готов.
Далее: durable knowledge по игрокам; повторы после FAILED и native fear/cooling; предметные резервы/debit; world-thread coordinator,
outbox consumer и reconciliation. Для игрового контакта по-прежнему нужны доверенные
native/external источники, полные версии subject/прав и настоящий Player.
При восстановлении сохранённый seed/снимок не считается доказательством этих прав.
[Текущий план](implementation-plan.md).
