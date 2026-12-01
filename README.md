# Genesis

Мод для **Hytale 0.7.7**, Java 25. Разработчик — **Zirion**, издатель — **if-else.dev**.

Цель — [GDD v0.8](specs/Genesis_GDD_RU_v0.8.md) и нормативные
JSON рядом с ним. Реализованы серверный плагин/asset pack, технический стенд
анатомии, чистый Core v0.7, config/loader, GEN1 и знания/паспорт. Генетический
результат ещё не подключён к игровым приручению, Искрам, росту или сохранениям.
[SQLite ledger](docs/stage-2a-sqlite-ledger.md) с CAS/журналом/outbox реализован как
внутренняя основа; [кандидат и сессия приручения](docs/stage-2a-candidate-taming-storage.md)
сохраняются и восстанавливаются после перезапуска процесса.
[Resume ACTIVE](docs/stage-2a-taming-resume.md) заново проверяет права и исключает
параллельное продолжение с сохранением seed/прогресса.
[Учёт world-spawn и Player preflight](docs/stage-0-v08-native-wild-player.md) проверены
на сервере с реальным клиентом; неизвестные owner/controller и версии прав сохраняют отказ.
[Новая попытка после прерывания](docs/stage-2a-taming-retry.md) проверяет cooldown,
сохраняет доверие и те же seed/геном; неизвестные права/тревога дают отказ. [SQLite lifecycle](docs/stage-2a-storage-bootstrap.md) подключён к запуску/остановке
плагина с постоянной identity и защитой от пустого fallback. Для нового хранилища `auto` выбирает `native`.
При первичной настройке можно указать `"provider": "sqlite"` или `"provider": "rocksdb"`.
На существующей базе `auto` открывает закреплённый провайдер.
[Настройка и проверка хранилища](docs/stage-2a-storage-bootstrap.md#выбор-и-защита-от-пустого-store).
Для переноса существующей базы используйте [офлайн-мигратор для native, SQLite и RocksDB](docs/stage-2a-storage-bootstrap.md#перенос-между-провайдерами).
Игровой coordinator
и возобновление контакта ещё не подключены.
Старый 12-локусный прототип v0.5 несовместим с v0.7.

0A/D13 в работе: Frozen Fox и оба wolf fixture прошли серверные циклы роли,
marker, restart и естественный UNLOAD/LOAD на 0.7.7 с равенством сериализованных
данных; [протокол/границы](docs/stage-0-v08-lifecycle-077.md). Лабораторный checkpoint покрывает выбранную память AI;
точное продолжение AI для приручения не требуется. Активный контакт/reset Fox и
обоих Wolf проверен в ограниченном headless-сценарии с NPC-якорем.
[Native world-spawn и Player preflight](docs/stage-0-v08-native-wild-player.md) проверены.
[Внешний review и версии встроенных прав Hytale](docs/stage-0-v08-control-authority.md#внешнее-покрытие-и-версия-прав)
готовы. [Версия живого NPC](docs/stage-0-v08-control-authority.md#версия-живого-npc)
проверена на Fox и обоих Wolf. Реальное внешнее покрытие, binding/Ready и игровой
допуск ещё открыты.
D01 принят на клиенте 0.7.2;
новые ассеты и клиентская приёмка 0.7.7 ещё нужны.

[Игровой план](docs/implementation-plan.md) · [Технический бэклог](docs/technical-backlog.md) ·
[Контракты v0.8](docs/gdd-v0.7-reconciliation.md) · [Правила работы](AGENTS.md).
Подробные журналы/дампы хранятся локально в игнорируемых `docs/.local/` и `run/`.

## Сборка

Нужен **JDK 25**. Используйте включённый Gradle Wrapper 9.6.0:

```sh
./gradlew clean build
```

Результат: `build/libs/Genesis-0.1.0-SNAPSHOT.jar`. `verifyPluginJar` входит
в `build` и проверяет манифест, ресурсы и отсутствие серверных классов/исходников
Blockbench в JAR. Полная проверка ядра, native codec, каталогов и упаковки:

```sh
./gradlew verifyDevelopment --console=plain
```

Нужен Python 3.10+; путь можно задать через `-PpythonExecutable=/path/to/python3`.
Проверки включают независимые GEN1/генетические векторы, native guards и
reference-suite v0.8 (`testGddGameplayReference`) на воспроизводимом пакете в build;
автоматизированной приёмки полного игрового цикла пока нет. Последний
зафиксированный результат — в плане.

Версии мода и API закреплены в `gradle.properties`. Серверный API загружается
из [официального Maven-репозитория](https://maven.hytale.com/release/com/hypixel/hytale/Server/maven-metadata.xml)
как `compileOnly` и не попадает в JAR мода. SQLite JDBC и native libraries
входят в тот же Genesis JAR вместе с исходными licenses; отдельная установка
драйвера не нужна.

В IntelliJ IDEA выберите JDK 25 для Project SDK и Gradle JVM, затем обновите
Gradle-проект. Для текущего macOS-окружения подходит JBR из установленной IDEA:

```sh
export JAVA_HOME="$HOME/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home"
./gradlew build
```

## Локальный сервер

Получите `Assets.zip` **версии 0.7.7** из обновлённого Hytale Launcher или
официального Downloader. Серверный JAR 0.7.7 Gradle загрузит самостоятельно.
Порядок получения файлов описан в
[официальном Server Manual](https://support.hytale.com/hc/en-us/articles/45326769420827-Hytale-Server-Manual).

```sh
./gradlew runServer -PhytaleAssets="/absolute/path/to/Assets.zip" --console=plain
```

Задача собирает мод, помещает его в `run/mods/Genesis.jar` и запускает сервер
из `run/`, слушая `127.0.0.1:5520` по UDP. Отправка ошибок в Sentry отключена.
Native access для серверных библиотек включён явно.
Конфигурация, логи и сохранения остаются в `run/`, который исключён из Git.
Для авторизации в консоли сервера выполните `/auth login device`.
Подключайтесь клиентом с той же версией игры; остановка сервера — `/stop`.

Для подключения с другого компьютера добавьте `-PhytaleBind=0.0.0.0:5520` к
`runServer`. На другом компьютере укажите локальный IP сервера и порт 5520;
для подключения через интернет пробросьте UDP 5520 на этот IP в роутере
и используйте внешний IP роутера. Оба клиента должны иметь версию 0.7.7.
Без параметра `hytaleBind` сервер по-прежнему слушает только `127.0.0.1:5520`.

[Проверенные артефакты 0.7.7 и ограничения](docs/hytale-0.7.7.md).
Серверный запуск проверен; клиентская приёмка новых ассетов остаётся отдельной задачей.

Для отладки:

```sh
./gradlew runServer -PhytaleAssets="/absolute/path/to/Assets.zip" --debug-jvm --console=plain
```

JVM ожидает подключения отладчика на порту `5005`; в IDEA используйте
Remote JVM Debug. `./gradlew stagePlugin` только подготавливает JAR в `run/mods/`.

Для установки на отдельный сервер скопируйте JAR из `build/libs/` в его `mods/`
и перезапустите сервер. При замене удалите прежний JAR Genesis, чтобы избежать
двух версий одного плагина. На Windows используйте `gradlew.bat`.

## Модели

Этап 0 — технический стенд сменной анатомии Клыкастых. Инструкция запуска,
команды и результаты проверок: [docs/stage-0-anatomy.md](docs/stage-0-anatomy.md).
Стенд подготовлен; клиентская приёмка и выбор способа визуализации ещё не завершены.

Каждый самостоятельный объект хранится в отдельном проекте Blockbench
в `art/models/<Name>/Genesis_<Name>.bbmodel`. Детали одного персонажа или предмета
с общей иерархией и анимациями остаются в одном проекте.
Экспортированные ресурсы размещаются в `src/main/resources/Common/`.
Порядок работы и договорённость о путях: [art/models/README.md](art/models/README.md).

## Тестовый NPC

`Genesis_TestNPC` — мирный манекен в бирюзовой рубашке с золотым знаком.
Он стоит на месте, слегка покачивается и поворачивает голову в анимации Idle.
Для демонстрации включены неуязвимость и отсутствие отбрасывания.
Естественный спавн, бой, торговля и награды для него не настроены.

1. Запустите сервер командой из раздела «Локальный сервер» и подключитесь
   клиентом Hytale **0.7.7** по адресу `127.0.0.1:5520`.
2. Для призыва нужны права оператора. В консоли сервера выполните
   `/op add <имя игрока>`, когда игрок подключён. На уже настроенном dev-сервере
   оператору повторно выдавать права не нужно.
3. В игровом чате выполните:

   ```text
   /npc spawn Genesis_TestNPC
   ```

   Это ID NPC-роли; команда создаёт NPC рядом с игроком. Выполняйте её
   на свободной ровной площадке. Для просмотра вариантов команды доступно
   `/npc spawn Genesis_TestNPC --help`. Чтобы NPC появился лицом к игроку,
   используйте `/npc spawn Genesis_TestNPC --facingRotation`.
4. Проверьте лицо и одежду, Idle-анимацию, масштаб и столкновения.
   Сам вызов NPC проверяйте из игрового чата: штатная команда требует игрока
   в мире, даже если указать координаты из консоли сервера.

Исходник: [Genesis_TestNPC.bbmodel](art/models/TestNPC/Genesis_TestNPC.bbmodel).
Превью: [preview.png](art/models/TestNPC/preview.png).
Модельный ассет — `Server/Models/Genesis/Genesis_TestNPC.json`,
NPC-роль — `Server/NPC/Roles/Genesis/Genesis_TestNPC.json`.
Ссылки в ModelAsset задаются относительно `Common/`; `Appearance` в роли
содержит ID ModelAsset. Регистрация этих ассетов через Java не требуется.

Основа рекомендаций: [официальное руководство по моделям Hytale](https://hytale.com/news/2025/12/an-introduction-to-making-models-for-hytale),
[Hytale Models для Blockbench](https://github.com/JannisX11/blockbench-plugins/blob/master/plugins/hytale_plugin/about.md)
и [текущая документация ModelAsset](https://docs.hytale.com/assets/models/).

Проверено 13.10.2026: `clean build` и `verifyPluginJar` прошли успешно,
сервер 0.7.0 загрузил Genesis asset pack, проверил новую Generic NPC-роль
и восстановил авторизацию. В Blockbench проверены модель и превью; отдельно
проверены все 60 UV-граней и соответствие анимационных целей узлам модели.
Внешний вид и анимация на игровом клиенте пока требуют ручной проверки.

Исследованные источники, история проверки API и правила разработки:
[AGENTS.md](AGENTS.md).
