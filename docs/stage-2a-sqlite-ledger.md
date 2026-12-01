# 2A: транзакционный SQLite ledger

**16.11.2026: низкоуровневый ledger DONE, этап 2A IN_PROGRESS.**
Реализована основа постоянных записей, журнала операций и outbox. [Типизированные кандидат/сессия](stage-2a-candidate-taming-storage.md) уже реализованы;
записи питомцев и игровой coordinator ещё не подключены.
[Plugin lifecycle/auto/sqlite](stage-2a-storage-bootstrap.md) реализован отдельно.
Никакой NPC не принят и ни один предмет не списан. GDD/нормативные JSON не изменены.

## Контракт и формат

[StateLedger](../src/main/java/dev/ifelse/zirion/genesis/core/persistence/StateLedger.java)
— внутренний асинхронный контракт без Hytale/SQL/сторонних модов, не стабильный Public API.
[SqliteLedger](../src/main/java/dev/ifelse/zirion/genesis/persistence/sqlite/SqliteLedger.java)
исполняет его через отдельный последовательный worker. Открытие, SQL, хеширование,
ожидание database lock и закрытие выполняются вне tick. Completion возвращать на
executor мира перед чтением/изменением ECS; не делать join/get на tick или worker.

Собственная **storage schema 1**, SQLite application ID `0x47454e53` (`GENS`) и
постоянный `storeId` UUID отделены от генетики 2/2/2, graph 1, GEN1 и authority epoch.
`storeId` задаётся при явном создании и проверяется при каждом открытии.

| Запись | Содержание / гарантия |
| --- | --- |
| state_records | Key = namespaced kind + UUID; revision, activationEpoch, format ID/version, непрозрачный BLOB, необязательная исходная NPC identity |
| operations | Уникальный operationId, hash идентичности запроса, hash всего commit-предложения, неизменные байты результата |
| operation_versions | Ревизии/epochs результата конкретной операции; позднейшее изменение записей не подменяет старый receipt |
| outbox | Глобально уникальный eventId, operationId, topic, format ID/version, BLOB, последовательность и durable ack |
| genesis_meta | Точная версия storage schema и постоянная идентичность store |

BLOB сохраняется побайтово через ImmutableBytes; ledger не переписывает неизвестный
формат и не считает его поддержанным. Декодирование/проверка genome/replay/extensions
и отказ зависимым операциям принадлежат будущим типизированным репозиториям.
Непрозрачные байты не являются доверенным provenance, GEN1-импортом или разрешением спавна.

`npc` — уникальный слот **канонической исходной идентичности** provider/world/entity UUID.
Одна identity не может принадлежать двум каноническим записям даже при конкурентной
первой записи. findNpc возвращает уже существующую запись, в том числе проигравшему
конкурентную первую запись. Связь нельзя молча удалить или переназначить. Будущие candidate/pet/session
записи связываются с этой канонической записью; не дублировать binding на каждом
дочернем payload. Текущая ECS-проекция/перенос между мирами — отдельный контракт.
Окончательная типизированная схема этих игровых записей пока TODO.

## Commit, повторы и доставка

Каждый commit использует `BEGIN IMMEDIATE`: проверки ожидаемых revision/epoch,
все изменения строк, receipt и outbox фиксируются одним COMMIT. Создание требует
отсутствующей записи и даёт revision 0; изменение увеличивает revision ровно на один.
ActivationEpoch не уменьшается; stale revision/epoch дают отказ. Физического удаления
строк/сброса ревизий и удаления истории дедупликации в API нет.

OperationKey включает operationId, actor UUID, action ID и серверные канонические
байты запроса. При повторе identity должна совпадать; изменение actor/action/intent
даёт OPERATION_ID_COLLISION. Commit дополнительно фиксирует хеш changes/events/result;
новое предложение под тем же ключом даёт PROPOSAL_CHANGED. Хеширование длинами
и версия формата hash v1 не связаны с GEN1/RFC8785.

`lookup(key)` нужен **до** нового расчёта RNG. Повтор точного commit возвращает
первоначальный receipt до проверки текущей CAS: другие операции уже могли изменить
запись. Ошибка до commit откатывает также журнал и outbox. Ошибка/обрыв ответа после
commit не означает rollback: перечитать lookup, а не заново генерировать результат.
Отмена future не отменяет уже принятую запись; closeAsync прекращает приём новых
запросов, завершает принятые и закрывает JDBC без блокировки вызывающего потока.
Отменённое открытие также не оставляет бесхозный connection/worker.

Outbox читается повторяемо по sequence, подтверждение eventId долговечно и идемпотентно.
Чтение не потребляет событие; модель доставки — **at least once**. Consumer должен
сверять актуальные revision/activationEpoch, дедуплицировать eventId и подтверждать
только выполненный эффект. Сам dispatcher/reconciliation ещё не реализован.
Commit в SQLite и изменение NPC/предметов не становятся одной транзакцией.

## Открытие, настройки и упаковка

`create(path,newStoreId,config,busyTimeout)` исключительно создаёт новый файл;
существующий файл, даже пустой, не перезаписывается. `open(path,expectedStoreId,...)`
требует непустую существующую базу и отключает CREATE в JDBC. Неизвестные application ID,
schema или storeId отклоняются **до** изменения настроек/инициализации схемы.
Повреждённая/потерянная/занятая база не заменяется новой. Ошибка создания может оставить
неполный файл: он сохраняется для явной диагностики, без автоматического удаления/сброса.

WAL/FULL берутся из переданного `ServerConfig.Sqlite` текущего нормативного config;
foreign_keys включён, фактические PRAGMA проверяются, при открытии выполняется quick_check.
Busy timeout передаётся серверным вызывающим кодом как технический deadline,
не является дополнительным балансным default. Path явно задаёт будущий bootstrap
из data directory/config filename; сам provider не выбирает каталог или запасную базу.
Выбор/запоминание auto/sqlite и управление через GenesisPlugin реализованы
в [StorageRuntime](stage-2a-storage-bootstrap.md). Там же описан отдельный
native-адаптер. PostgreSQL и миграция с backup остаются TODO. Ошибка выбранного
хранилища не создаёт пустую замену.

Закреплён `org.xerial:sqlite-jdbc:3.54.1.0`. Driver, native libraries и service metadata
входят в **один Genesis JAR**; внешняя JDBC-установка не нужна. Два исходных LICENSE
сохранены в `META-INF/maven/org.xerial/sqlite-jdbc/`. Hytale API остаётся compileOnly,
чужой manifest/module-info и подписи dependency не заменяют manifest Genesis.
Упаковка воспроизводима, дубликаты файлов отклоняются.

Основание поведения — [SQLite transactions](https://www.sqlite.org/lang_transaction.html),
[PRAGMA](https://www.sqlite.org/pragma.html) и [официальный Xerial driver](https://github.com/xerial/sqlite-jdbc).
Документация библиотек дополняется реальными тестами ниже; она не заменяет игровую приёмку.

## Проверки и границы

`verifyDevelopment` PASS: **670 JUnit / 39 Python валидатора / 25 reference**,
без ошибок/пропусков. Новые 19 JUnit включают:

- close/reopen с точными BLOB/format/revision/epoch и неизменным receipt;
- повторы после более позднего изменения, подмену actor/action/request/result;
- CAS из двух connections и конкурентную первую привязку к одному NPC;
- rollback нескольких записей, журнала и outbox при stale CAS/дубликате eventId;
- сохранение pending/ack, busy writer без fallback, чужую/пустую/отсутствующую/
  повреждённую базу, другую identity и неизвестную схему;
- закрытие с запросом в полёте и отмену future без ложного предположения о rollback;
- **три отдельные JVM с Runtime.halt**: после state, после outbox и после COMMIT.
  В первых двух случаях после reopen старые данные/нет операции/нет события;
  после COMMIT — новый receipt и ровно одно событие. Повтор не увеличивает ревизию дважды;
- отдельную JVM только с plugin JAR и тестовым main: create/commit/close/reopen,
  включая path с пробелами/Unicode/`#?`, без серверного или внешнего JDBC JAR.

Единый JAR загрузился на изолированном Hytale 0.7.7; Genesis/asset pack включены,
сервер остановлен штатно. Этот bootstrap не открывал игровой store и не менял NPC.
SQL/JNI исполнены на текущем macOS; присутствие Windows/Linux native ресурсов проверено
в упаковке, их исполнение здесь не подтверждено. Логи/базы/child-process артефакты —
в игнорируемом build/tmp и run; пользовательские миры и базы не изменены.

Это проверка provider primitives и восстановления после **аварии процесса**, не тест
отключения питания/поломки диска. Результаты native-адаптера зафиксированы
отдельно в контракте запуска хранилища.
Полный игровой store, права/Before перед commit, собственные записи provenance/control,
knowledge, предметные резервы и ECS fencing остаются TODO.
Wild replay/taming snapshots сохраняются отдельным типизированным репозиторием.
[Технический бэклог](technical-backlog.md) сохраняет 2A IN_PROGRESS и закрытый игровой допуск.
