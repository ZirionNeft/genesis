# 2A: запуск и остановка SQLite в плагине

**DONE 16.11.2026: lifecycle SQLite и серверный restart 0.7.7.**
[StorageRuntime](../src/main/java/dev/ifelse/zirion/genesis/persistence/StorageRuntime.java)
подключён к start/shutdown GenesisPlugin. Этап 2A остаётся IN_PROGRESS:
игровой coordinator, предметные резервы, knowledge и ECS reconciliation ещё открыты.

## Выбор и защита от пустого store

Из валидного runtime config берётся storage. `auto` сейчас выбирает SQLite:
native всё ещё NOT_QUALIFIED. Явные hytale_native/postgresql недоступны и дают отказ,
без перехода на SQLite. После первого выбора identity/backend/filename закреплены;
auto не пересматривает старый выбор при следующих запусках. Изменение filename или
backend требует явной миграции с backup, такой миграции пока нет.

В getDataDirectory() плагина хранятся:

- `genesis-storage.identity`: формат genesis-storage-v1, фактический provider,
  store UUID, filename и фаза INITIALIZING/READY;
- `genesis-storage.lock`: постоянный признак прежней инициализации и OS file lock
  на всё время владения открытым store;
- файл из config.storage.sqlite.file и его штатные WAL/SHM.

Первое создание допускается только без прежнего lock/selection/database/sidecars.
Сначала эксклюзивно создаётся и fsync-ится INITIALIZING selection, затем новая база,
после успешной проверки — fsync временного READY-файла и atomic rename с fsync каталога.
При прерывании промежуточная фаза/артефакты сохраняются для явного восстановления;
автоматического удаления или повторного создания нет. Неподдержанный atomic/fsync
контракт filesystem даёт отказ, а не ослабленный режим. Исполнение проверено на macOS.

На повторном запуске вызывается только SqliteLedger.open с сохранённым storeId.
Потерянная/пустая/повреждённая база, отсутствующая/неизвестная selection, несовпадающая
identity/schema, INITIALIZING и конкурентный владелец дают FAILED. Файл базы не
заменяется. Потеря и selection, и database также не означает новый store, пока
сохранился прежний lock. При ручном восстановлении вернуть согласованную резервную
копию; не удалять metadata/lock и не менять фазу наугад. Эти файлы не являются
provenance/owner/controller NPC или полной версией игровых прав.

## Async lifecycle

Старт возвращает состояние OPENING; открытие/fsync/JDBC идут на отдельных lifecycle/
SQLite workers. READY публикуется только после проверки базы/identity и durable runtime epoch
для [resume fencing](stage-2a-taming-resume.md). При
недоступном config store не открывается; при ошибке сохраняется FAILED без fallback.
Ассеты/диагностика плагина могут оставаться доступны, изменяющие игровые операции — нет.

Внутренний storage().use(callback) допускает только READY, отслеживает возвращённую
цепочку candidate/session repository и не раскрывает raw ledger. Callback обязан
вернуть future **всей** своей работы и не удерживать borrowed repository для поздних
запросов. Это внутренний API доверенного server-кода, не клиентский endpoint или sandbox
от произвольного Java-плагина. Отмена caller future не исключает принятую работу из drain.
Перед ECS нужно вернуться executor-ом в поток мира.

closeAsync сначала закрывает приём запросов, ждёт завершения принятых цепочек,
закрывает JDBC, освобождает OS lock и workers. Stop во время OPENING не публикует
доступный store и также освобождает ресурсы. INITIALIZING при сбое не исправляется.
Plugin shutdown на обычном lifecycle thread ждёт drain до 30 секунд; таймаут/ошибка
явно логируются, не объявляются успешным закрытием. WorldThread не блокируется:
если shutdown неожиданно вызван там, drain продолжается асинхронно с явным сообщением.
Busy deadline 3 секунды и shutdown deadline — технические ограничения lifecycle,
не дополнительная таблица игрового баланса.

## Проверка

`verifyDevelopment` PASS: **693 JUnit / 39 Python валидатора / 25 reference**,
без ошибок/пропусков. Восемь новых lifecycle-тестов проверяют create/reopen,
единственного владельца, missing/corrupt/orphan/INITIALIZING selection, смену пути,
явный unavailable provider, stop во время открытия и drain отменённого caller view.
Сохранены typed snapshot/replay и process-crash проверки ledger.

На настоящем сервере **Hytale 0.7.7** выполнен изолированный прогон:

1. GenesisPlugin.start открыл новый SQLite store через getDataDirectory(); test-only
   companion записал кандидата и первый ход сессии через storage().use.
2. Штатный stop: CLOSED/drained=true на нативном ShutdownThread, exit 0.
3. Повторный запуск: тот же store UUID; прежние полный геном, seed, contactSeed,
   trust/fear/counters, session revision; генератор нового кандидата запрещён тестом.
4. После stop файл базы временно убран с сохранением оригинала: следующий start
   дал FAILED, замещающего genesis.db не появилось, selection осталась прежней.
5. После stop исходный файл явно возвращён: повторное чтение кандидата/сессии PASS
   с прежней identity. Сервер остановлен штатно.

Test-only StorageServerHarness и фиксированная wild policy существуют только в
тестовых исходниках/локальном companion JAR; в Genesis JAR их нет. Прогон не менял
ванильных NPC, пользовательских миров/баз, не списывал еду и не выполнял adopt.
Логи/metadata/данные — в игнорируемом run/genesis-lifecycle-077-lab, UUID и дампы
в Git не записываются. Физическое отключение питания и повреждение диска не тестировались.

Восстановленная ACTIVE/SUCCEEDED запись по-прежнему требует свежих игровых проверок;
плагин не возобновляет контакт автоматически. [Явный resume ACTIVE](stage-2a-taming-resume.md)
со свежим admission и CAS claim готов; продолжения проходят тот же READY gate/drain.
[Retry INTERRUPTED](stage-2a-taming-retry.md) готов; далее повторы после FAILED,
источник тревоги, резервы предметов, trusted native/external
источники и игровой coordinator с ECS.
[План](implementation-plan.md), [typed snapshots](stage-2a-candidate-taming-storage.md).
